package io.github.aiops.workbench.connector;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Standard platform-agnostic read-only integration envelope (contract v1.0) and ingest outcomes. */
public record ConnectorEnvelope(
        String contractVersion,
        String recordType,
        String sourceSystem,
        String connectionId,
        String sourceEventId,
        String sourceRevision,
        String observedAt,
        String receivedAt,
        String dataClass,
        String locator,
        Map<String, Object> payload) {

    public record ValidationError(String code, String field, String message) {}

    public enum IngestStatus { ACCEPTED, DEDUPLICATED, CONFLICTED, REJECTED }

    public record IngestResult(
            IngestStatus status,
            UUID envelopeId,
            UUID conflictId,
            String contentDigest,
            List<ValidationError> errors) {
        public IngestResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    public record BatchIngestReport(
            int accepted,
            int deduplicated,
            int conflicted,
            int rejected,
            List<IngestResult> results) {
        public BatchIngestReport {
            results = results == null ? List.of() : List.copyOf(results);
        }

        public int total() {
            return accepted + deduplicated + conflicted + rejected;
        }
    }

    public record StoredEnvelope(
            UUID id,
            String connectionId,
            String recordType,
            String sourceSystem,
            String sourceEventId,
            String sourceRevision,
            String dataClass,
            String locator,
            Instant observedAt,
            Instant receivedAt,
            Instant ingestedAt,
            String contentDigest,
            String payloadJson) {}

    public record ConflictRecord(
            UUID id,
            String connectionId,
            String recordType,
            String sourceSystem,
            String sourceEventId,
            String sourceRevision,
            String existingDigest,
            String incomingDigest,
            UUID existingEnvelopeId,
            Instant detectedAt) {}
}
