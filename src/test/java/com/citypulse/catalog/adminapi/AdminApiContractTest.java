package com.citypulse.catalog.adminapi;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class AdminApiContractTest {

    private static final Path ROLE_SCRIPT = Path.of("../platform-infrastructure/scripts/create-admin-role.sql");
    private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("citypulse_catalog")
            .withUsername("citypulse")
            .withPassword("citypulse");

    private static String seededSettings;

    @BeforeAll
    static void migrateAndCreateRole() throws Exception {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .load().migrate();
        // Read now: clean() truncates the seed before each test.
        seededSettings = ownerString("SELECT string_agg(key || '=' || type || ':' || value, ',' ORDER BY key)"
                + " FROM admin_api.runtime_config WHERE key LIKE 'admin.%'");
        if (Files.exists(ROLE_SCRIPT)) {
            POSTGRES.copyFileToContainer(MountableFile.forHostPath(ROLE_SCRIPT), "/tmp/create-admin-role.sql");
            var result = POSTGRES.execInContainer("psql", "-v", "ON_ERROR_STOP=1",
                    "-v", "admin_password=" + ADMIN_PASSWORD,
                    "-U", POSTGRES.getUsername(), "-d", POSTGRES.getDatabaseName(),
                    "-f", "/tmp/create-admin-role.sql");
            assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        } else {
            // platform-infrastructure is not checked out next to this repo (CI): enable login directly.
            System.err.println("create-admin-role.sql not found at " + ROLE_SCRIPT.toAbsolutePath()
                    + "; enabling paname_admin login without the script");
            try (Connection owner = owner(); Statement st = owner.createStatement()) {
                st.execute("ALTER ROLE paname_admin LOGIN PASSWORD '" + ADMIN_PASSWORD + "'");
            }
        }
    }

    @BeforeEach
    void clean() throws SQLException {
        ownerExec("TRUNCATE events, feedback_submissions, event_reports, admin_api.runtime_config, admin_api.audit_log CASCADE");
    }

    @Test
    void adminCannotReadPublicTables() {
        assertDenied("SELECT * FROM public.events");
        assertDenied("SELECT * FROM public.feedback_submissions");
        assertDenied("SELECT * FROM ops.job_runs");
    }

    @Test
    void adminCannotDdl() throws SQLException {
        assertDenied("CREATE TABLE public.sneaky (i int)");
        assertDenied("CREATE TABLE admin_api.sneaky (i int)");
        assertDenied("DROP VIEW admin_api.feedback_v");
        assertDenied("INSERT INTO admin_api.runtime_config (key, value, type) VALUES ('x', '1', 'INT')");

        ownerExec("CREATE OR REPLACE FUNCTION admin_api.added_later() RETURNS int LANGUAGE sql AS 'SELECT 1'");
        assertDenied("SELECT admin_api.added_later()");
    }

    @Test
    void setRuntimeConfigRejectsP1M() throws SQLException {
        ownerExec("INSERT INTO admin_api.runtime_config (key, value, type) VALUES ('enrichment.interval', 'PT10M', 'DURATION')");

        for (String bad : new String[]{"P1M", "P1DT", "PT1.1234567890S"}) {
            assertThatThrownBy(() -> adminExec("SELECT admin_api.set_runtime_config('enrichment.interval', '" + bad + "', 'alice')"))
                    .as(bad).isInstanceOf(SQLException.class);
        }
        adminExec("SELECT admin_api.set_runtime_config('enrichment.interval', 'PT1.5S', 'alice')");
        adminExec("SELECT admin_api.set_runtime_config('enrichment.interval', 'P1DT2H', 'alice')");
        adminExec("SELECT admin_api.set_runtime_config('enrichment.interval', 'PT1H30M', 'alice')");

        assertThat(adminString("SELECT value || '|' || updated_by FROM admin_api.runtime_config_v WHERE key = 'enrichment.interval'"))
                .isEqualTo("PT1H30M|alice");
    }

    @Test
    void setRuntimeConfigRejectsIntOverflow() throws SQLException {
        ownerExec("INSERT INTO admin_api.runtime_config (key, value, type) VALUES ('enrichment.daily-budget', '400', 'INT')");

        assertThatThrownBy(() -> adminExec("SELECT admin_api.set_runtime_config('enrichment.daily-budget', '2147483648', 'alice')"))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> adminExec("SELECT admin_api.set_runtime_config('enrichment.daily-budget', '-1', 'alice')"))
                .isInstanceOf(SQLException.class);
        adminExec("SELECT admin_api.set_runtime_config('enrichment.daily-budget', '2147483647', 'alice')");

        assertThat(adminString("SELECT value FROM admin_api.runtime_config_v WHERE key = 'enrichment.daily-budget'"))
                .isEqualTo("2147483647");
    }

    @Test
    void adminCanSaveItsJsonSettings() throws SQLException {
        assertThat(seededSettings).isEqualTo("admin.checks=STRING:{},admin.notifications=STRING:{},admin.sessions-valid-after=STRING:0");
        ownerExec("INSERT INTO admin_api.runtime_config (key, value, type) VALUES ('admin.checks', '{}', 'STRING')");

        adminExec("SELECT admin_api.set_runtime_config('admin.checks', '{\"confirm\":3}', 'alice')");

        assertThat(adminString("SELECT value::jsonb ->> 'confirm' FROM admin_api.runtime_config_v WHERE key = 'admin.checks'"))
                .isEqualTo("3");
    }

    @Test
    void adminReadsEventPhotoAndCredit() throws SQLException {
        insertEvent("p1", "now() + interval '1 day'", "now() + interval '1 day 2 hours'");
        ownerExec("UPDATE events SET image_url = 'https://cdn.paris.fr/a.jpg', image_credit = 'Mairie' WHERE id = 'p1'");

        assertThat(adminString("SELECT image_url || '|' || image_credit || '|' || has_image FROM admin_api.events_v WHERE id = 'p1'"))
                .isEqualTo("https://cdn.paris.fr/a.jpg|Mairie|true");
    }

    @Test
    void statusChangeWritesAuditRow() throws SQLException {
        ownerExec("INSERT INTO feedback_submissions (id, type, message, created_at) VALUES (7, 'IDEA', 'hi', now())");

        adminExec("SELECT admin_api.set_feedback_status(7, 'RESOLVED', 'alice', 'done')");

        assertThat(adminString("SELECT status || '|' || internal_note || '|' || (processed_at IS NOT NULL) FROM admin_api.feedback_v WHERE id = 7"))
                .isEqualTo("RESOLVED|done|true");
        assertThat(adminString("SELECT actor || '|' || action || '|' || target FROM admin_api.audit_log_v"))
                .isEqualTo("alice|set_feedback_status|7");
        assertThatThrownBy(() -> adminExec("SELECT admin_api.set_feedback_status(7, 'BOGUS', 'alice')"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void catalogHealthCountsInvertedTimes() throws SQLException {
        insertEvent("ok", "now() + interval '1 day'", "now() + interval '1 day 2 hours'");
        insertEvent("inverted", "now() + interval '1 day'", "now() + interval '1 day' - interval '3 hours'");
        insertEvent("ended", "now() - interval '3 days'", "now() - interval '2 days'");

        assertThat(adminString("SELECT live_events || '|' || ended_events || '|' || inverted_display_times FROM admin_api.catalog_health_v"))
                .isEqualTo("2|1|1");
    }

    @Test
    void eventAndAlertFunctionsRunAsAdmin() throws SQLException {
        insertEvent("e1", "now() + interval '1 day'", "now() + interval '1 day 2 hours'");
        ownerExec("INSERT INTO event_enrichment (event_id, enrichment_model, enrichment_version, enrichment_source_version, enriched_at)"
                + " VALUES ('e1', 'gemini', 1, now(), now())");
        ownerExec("INSERT INTO ops.event_enrichment_attempts (event_id, last_attempt_at, failures) VALUES ('e1', now(), 2)");

        adminExec("SELECT admin_api.set_event_hidden('e1', true, 'alice', 'spam')");
        adminExec("SELECT admin_api.set_event_pin('e1', now() + interval '2 days', 'alice')");
        adminExec("SELECT admin_api.request_reenrich('e1', 'alice')");
        adminExec("SELECT admin_api.set_alert_state('import', 'red', 'checker', true)");
        adminExec("SELECT admin_api.mute_alert('import', now() + interval '1 hour', 'alice')");

        assertThat(adminString("SELECT hidden || '|' || (pinned_until IS NOT NULL) || '|' || enrichment_status || '|' || enrichment_failures"
                + " FROM admin_api.events_v WHERE id = 'e1'")).isEqualTo("true|true|STALE|0");
        assertThat(adminString("SELECT enrichment_version || '|' || cardinality(mood_affinities) FROM admin_api.events_v WHERE id = 'e1'"))
                .isEqualTo("0|0");
        assertThat(adminString("SELECT status || '|' || (last_notified_at IS NOT NULL) || '|' || (muted_until IS NOT NULL)"
                + " FROM admin_api.alert_state_v WHERE check_key = 'import'")).isEqualTo("red|true|true");
        assertThat(adminString("SELECT count(*) FROM admin_api.audit_log_v")).isEqualTo("5");
        assertThatThrownBy(() -> adminExec("SELECT admin_api.set_event_hidden('missing', true, 'alice', null)"))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> adminExec("SELECT admin_api.set_event_pin('e1', now(), '  ')"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void reenrichClearsAttempt() throws SQLException {
        insertEvent("r1", "now() + interval '1 day'", "now() + interval '1 day 2 hours'");
        ownerExec("INSERT INTO event_enrichment (event_id, enrichment_model, enrichment_version, enrichment_source_version, enriched_at)"
                + " VALUES ('r1', 'gemini', 1, now(), now())");
        ownerExec("INSERT INTO ops.event_enrichment_attempts (event_id, last_attempt_at, failures) VALUES ('r1', now(), 3)");

        adminExec("SELECT admin_api.request_reenrich('r1', 'alice')");

        assertThat(ownerString("SELECT count(*) FROM ops.event_enrichment_attempts WHERE event_id = 'r1'")).isEqualTo("0");
        assertThat(ownerString("SELECT (enrichment_source_version IS NULL) || '|' || enrichment_version FROM event_enrichment WHERE event_id = 'r1'"))
                .isEqualTo("true|0");
    }

    private static void insertEvent(String id, String start, String end) throws SQLException {
        ownerExec("INSERT INTO events (id, title, slug, start_date, end_date, created_at, updated_at, version) VALUES ('"
                + id + "', '" + id + "', '" + id + "', (" + start + ") AT TIME ZONE 'UTC', (" + end + ") AT TIME ZONE 'UTC', now(), now(), 0)");
        ownerExec("INSERT INTO event_occurrences (event_id, start_date, end_date) VALUES ('"
                + id + "', (" + start + ") AT TIME ZONE 'UTC', (" + end + ") AT TIME ZONE 'UTC')");
    }

    private static void assertDenied(String sql) {
        assertThatThrownBy(() -> adminExec(sql))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("42501"));
    }

    private static Connection owner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Connection admin() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "paname_admin", ADMIN_PASSWORD);
    }

    private static void ownerExec(String sql) throws SQLException {
        try (Connection c = owner(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static void adminExec(String sql) throws SQLException {
        try (Connection c = admin(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static String adminString(String sql) throws SQLException {
        try (Connection c = admin(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).as("one row from: " + sql).isTrue();
            return rs.getString(1);
        }
    }

    private static String ownerString(String sql) throws SQLException {
        try (Connection c = owner(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).as("one row from: " + sql).isTrue();
            return rs.getString(1);
        }
    }
}
