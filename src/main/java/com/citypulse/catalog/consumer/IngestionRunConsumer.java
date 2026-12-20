package com.citypulse.catalog.consumer;

import com.citypulse.catalog.ops.JobRunRecorder;
import com.citypulse.events.avro.IngestionRunSummary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class IngestionRunConsumer {

    private final JobRunRecorder recorder;

    @KafkaListener(topics = "${app.kafka.topic.ingestion-runs}", containerFactory = "ingestionRunListenerContainerFactory")
    public void consume(IngestionRunSummary run) {
        if (run == null) {
            log.warn("Skipping empty ingestion run summary");
            return;
        }
        recorder.record("INGESTION", run.getStartedAt(), run.getFinishedAt(), run.getStatus(), Map.of(
                "fetched", run.getFetched(), "published", run.getPublished(),
                "skipped", run.getSkipped(), "failed", run.getFailed()), run.getError());
        log.info("Ingestion run recorded status={}, startedAt={}", run.getStatus(), run.getStartedAt());
    }
}
