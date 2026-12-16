package io.agentscope.examples.payroll.kb;

import java.time.Instant;

/** kb_es_sync 的领域模型与常量。 */
public final class KbEsSyncModels {

    public enum DesiredState {
        UPSERT,
        DELETE;

        public static DesiredState parse(String value, DesiredState fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            return switch (value.trim().toUpperCase(java.util.Locale.ROOT)) {
                case "UPSERT" -> UPSERT;
                case "DELETE" -> DELETE;
                default -> fallback;
            };
        }
    }

    public enum SyncStatus {
        PENDING,
        PROCESSING,
        SYNCED,
        FAILED;

        public static SyncStatus parse(String value, SyncStatus fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            try {
                return SyncStatus.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return fallback;
            }
        }
    }

    public enum FailureType {
        TRANSIENT,
        PERMANENT;

        public static FailureType parse(String value) {
            if (value == null || value.isBlank()) {
                return null;
            }
            try {
                return FailureType.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    public record EsSyncRow(
            long syncId,
            long seriesId,
            long documentId,
            DesiredState desiredState,
            long revision,
            Long syncedRevision,
            SyncStatus syncStatus,
            int attempts,
            Instant nextRetryAt,
            Instant leaseUntil,
            String leaseToken,
            FailureType failureType,
            String lastErrorCode,
            String lastError,
            String indexUuid,
            Instant lastSyncedAt,
            Instant createdAt,
            Instant updatedAt) {}

    private KbEsSyncModels() {}
}
