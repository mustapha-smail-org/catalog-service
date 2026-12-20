package com.citypulse.catalog.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Settings the back office can change at runtime (admin_api.runtime_config), cached 30 s.
 * Missing, unreadable or unparseable values fall back to the caller's default.
 */
@Slf4j
@Service
public class RuntimeConfigService {

    static final Duration TTL = Duration.ofSeconds(30);

    private record Entry(String value, Instant loadedAt) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    public RuntimeConfigService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public int getInt(String key, int defaultValue) {
        return parse(key, defaultValue, Integer::parseInt);
    }

    public Duration getDuration(String key, Duration defaultValue) {
        return parse(key, defaultValue, Duration::parse);
    }

    public boolean getBool(String key, boolean defaultValue) {
        return parse(key, defaultValue, value -> {
            if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
                throw new IllegalArgumentException(value);
            }
            return Boolean.parseBoolean(value);
        });
    }

    private <T> T parse(String key, T defaultValue, Function<String, T> parser) {
        String raw = raw(key);
        if (raw == null) {
            return defaultValue;
        }
        try {
            return parser.apply(raw.trim());
        } catch (RuntimeException exception) {
            if (warned.add(key + "=" + raw)) {
                log.warn("Invalid runtime config {}='{}', using default {}", key, raw, defaultValue);
            }
            return defaultValue;
        }
    }

    private String raw(String key) {
        Instant now = clock.instant();
        Entry entry = cache.get(key);
        if (entry != null && !now.isBefore(entry.loadedAt()) && now.isBefore(entry.loadedAt().plus(TTL))) {
            return entry.value();
        }
        String value = null;
        try {
            List<String> rows = jdbc.queryForList(
                    "SELECT value FROM admin_api.runtime_config WHERE key = ?", String.class, key);
            value = rows.isEmpty() ? null : rows.getFirst();
        } catch (DataAccessException exception) {
            log.warn("Runtime config {} unreadable: {}", key, exception.toString());
        }
        cache.put(key, new Entry(value, now));
        return value;
    }
}
