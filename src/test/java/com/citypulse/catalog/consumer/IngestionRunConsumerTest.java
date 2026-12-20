package com.citypulse.catalog.consumer;

import com.citypulse.catalog.ops.JobRunRecorder;
import com.citypulse.events.avro.IngestionRunSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IngestionRunConsumerTest {

    @Mock
    private JobRunRecorder recorder;

    @InjectMocks
    private IngestionRunConsumer consumer;

    @Test
    void consumerWritesJobRun() {
        Instant started = Instant.parse("2026-12-20T03:00:00Z");
        Instant finished = Instant.parse("2026-12-20T03:02:00Z");

        consumer.consume(new IngestionRunSummary(started, finished, "FAILED", 120, 100, 15, 5, "boom"));

        verify(recorder).record("INGESTION", started, finished, "FAILED",
                Map.of("fetched", 120, "published", 100, "skipped", 15, "failed", 5), "boom");
    }

    @Test
    void skipsNullPayload() {
        consumer.consume(null);

        verify(recorder, never()).record(any(), any(), any(), any(), any(), any());
    }
}
