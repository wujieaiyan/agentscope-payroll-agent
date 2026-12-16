package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.EsSyncRow;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.FailureType;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.SyncStatus;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * ES 索引补偿执行器：{@code syncNow} 写后立即同步与 worker 轮询共用同一状态机（规格 §5.4）。
 *
 * <p>认领前不信任 {@code desired_state} 快照：认领后按 MySQL 当前状态推导实际动作，发起 ES 调用前
 * 复核 revision 与 lease_token，成功/失败回写全部带 CAS 条件。
 */
@Service
public class KbEsSyncService {

    private static final Logger log = LoggerFactory.getLogger(KbEsSyncService.class);

    public enum SyncOutcome {
        SYNCED,
        PENDING,
        PROCESSING,
        FAILED,
        SKIPPED
    }

    /** 单行执行结果；{@code globalFailure=true} 时 worker 需提前结束本批。 */
    public record Execution(SyncOutcome outcome, boolean globalFailure) {}

    private static final int MAX_ERROR_LENGTH = 500;
    private static final long GLOBAL_LOG_INTERVAL_MILLIS = 30_000L;

    private static final AtomicLong PENDING_GAUGE = new AtomicLong();
    private static final AtomicLong PERMANENT_FAILED_GAUGE = new AtomicLong();
    private static final AtomicLong TRANSIENT_FAILED_GAUGE = new AtomicLong();
    private static final AtomicBoolean GAUGES_REGISTERED = new AtomicBoolean();
    private static final Map<String, Timer> TIMERS = new ConcurrentHashMap<>();

    private final KbEsSyncStore syncStore;
    private final KbDocumentStore documentStore;
    private final KbChunkStore chunkStore;
    private final KbSeriesStore seriesStore;
    private final KbElasticsearchService elasticsearchService;
    private final KbEsSyncSettings settings;
    private final AtomicLong lastGlobalLogMillis = new AtomicLong();

    public KbEsSyncService(
            KbEsSyncStore syncStore,
            KbDocumentStore documentStore,
            KbChunkStore chunkStore,
            KbSeriesStore seriesStore,
            KbElasticsearchService elasticsearchService,
            KbEsSyncSettings settings) {
        this.syncStore = syncStore;
        this.documentStore = documentStore;
        this.chunkStore = chunkStore;
        this.seriesStore = seriesStore;
        this.elasticsearchService = elasticsearchService;
        this.settings = settings;
        registerGauges();
    }

    private static void registerGauges() {
        if (!GAUGES_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        Gauge.builder("payroll.kb.es.sync.pending", PENDING_GAUGE, AtomicLong::doubleValue)
                .description("待同步（PENDING/PROCESSING）的 ES 索引补偿行数")
                .register(Metrics.globalRegistry);
        Gauge.builder(
                        "payroll.kb.es.sync.failed",
                        PERMANENT_FAILED_GAUGE,
                        AtomicLong::doubleValue)
                .description("ES 索引补偿永久失败行数")
                .tag("failure_type", "permanent")
                .register(Metrics.globalRegistry);
        Gauge.builder(
                        "payroll.kb.es.sync.failed",
                        TRANSIENT_FAILED_GAUGE,
                        AtomicLong::doubleValue)
                .description("ES 索引补偿瞬时失败行数")
                .tag("failure_type", "transient")
                .register(Metrics.globalRegistry);
    }

    /** 该系列是否存在未完成的同步行；护栏仅在补偿启用时据此降级本地检索。 */
    public boolean hasUnsynced(long seriesId) {
        if (!settings.writesEnabled()) {
            return false;
        }
        return syncStore.hasUnsynced(seriesId);
    }

    /**
     * 写路径提交后的一次同步尝试：取行 → 尝试认领（忽略 next_retry_at 以支持立即重试）→ 执行 → CAS 回写。
     * 失败只落行状态并返回，不向调用方抛 ES 故障。
     */
    public SyncOutcome syncNow(long seriesId, long documentId) {
        if (!settings.writesEnabled()) {
            return SyncOutcome.SKIPPED;
        }
        try {
            Optional<EsSyncRow> rowOpt = syncStore.findByTarget(seriesId, documentId);
            if (rowOpt.isEmpty()) {
                return SyncOutcome.SKIPPED;
            }
            EsSyncRow row = rowOpt.get();
            Instant now = Instant.now();
            String token = UUID.randomUUID().toString();
            Instant leaseUntil = now.plusSeconds(settings.leaseSeconds());
            if (!syncStore.claim(
                    row.syncId(), row.revision(), token, now, leaseUntil, true)) {
                return statusOutcome(syncStore.findByTarget(seriesId, documentId));
            }
            return execute(row, token).outcome();
        } catch (RuntimeException e) {
            log.warn(
                    "[知识库][ES同步] 写后立即同步异常：seriesId={}，documentId={}，原因={}",
                    seriesId,
                    documentId,
                    truncate(e.getMessage(), 200));
            return SyncOutcome.PENDING;
        }
    }

    /**
     * worker 认领并执行一条到期行；返回 false 表示遇到全局瞬时故障，本批应提前结束。
     */
    public boolean processDueRow(EsSyncRow row) {
        Instant now = Instant.now();
        String token = UUID.randomUUID().toString();
        Instant leaseUntil = now.plusSeconds(settings.leaseSeconds());
        if (!syncStore.claim(row.syncId(), row.revision(), token, now, leaseUntil, false)) {
            return true;
        }
        return !execute(row, token).globalFailure();
    }

    /** 清理超过保留期的 SYNCED 行；FAILED 行不自动删除。 */
    public int cleanupSynced(Instant now) {
        int days = settings.syncedRetentionDays();
        if (days <= 0) {
            return 0;
        }
        return syncStore.deleteSyncedBefore(now.minus(Duration.ofDays(days)));
    }

    /** 刷新待同步/失败 gauge；worker 每轮与每次同步后调用。 */
    public void refreshGauges() {
        try {
            long pending = 0;
            long permanent = 0;
            long transientFailed = 0;
            for (var row : syncStore.countStatus(null)) {
                if ("PENDING".equalsIgnoreCase(row.syncStatus())
                        || "PROCESSING".equalsIgnoreCase(row.syncStatus())) {
                    pending += row.count();
                } else if ("FAILED".equalsIgnoreCase(row.syncStatus())) {
                    if ("PERMANENT".equalsIgnoreCase(row.failureType())) {
                        permanent += row.count();
                    } else {
                        transientFailed += row.count();
                    }
                }
            }
            PENDING_GAUGE.set(pending);
            PERMANENT_FAILED_GAUGE.set(permanent);
            TRANSIENT_FAILED_GAUGE.set(transientFailed);
        } catch (RuntimeException e) {
            log.debug("[知识库][ES同步] 刷新指标失败：{}", e.getMessage());
        }
    }

    private Execution execute(EsSyncRow row, String token) {
        long started = System.nanoTime();
        String stateTag = "delete";
        try {
            Optional<EsSyncRow> freshOpt = syncStore.findById(row.syncId());
            if (freshOpt.isEmpty()) {
                return new Execution(SyncOutcome.SKIPPED, false);
            }
            EsSyncRow fresh = freshOpt.get();
            if (fresh.revision() != row.revision() || !token.equals(fresh.leaseToken())) {
                log.debug(
                        "[知识库][ES同步] 认领后行已变更，中止本次执行：syncId={}，seriesId={}，documentId={}",
                        row.syncId(),
                        row.seriesId(),
                        row.documentId());
                return new Execution(SyncOutcome.SKIPPED, false);
            }
            long revision = row.revision();
            boolean upsert;
            if (row.documentId() == 0L) {
                if (seriesStore.findById(row.seriesId(), false).isPresent()) {
                    throw new KbEsStaleExecutionException("SERIES_STILL_ALIVE");
                }
                elasticsearchService.deleteSeriesStrict(row.seriesId());
                upsert = false;
            } else {
                Optional<Document> docOpt = documentStore.findById(row.documentId());
                Document doc = docOpt.orElse(null);
                boolean shouldIndex =
                        doc != null
                                && doc.deletedAt() == null
                                && doc.status() == DocStatus.READY;
                List<Chunk> active =
                        shouldIndex
                                ? chunkStore.findActiveIndexableByDocument(row.documentId())
                                : List.of();
                if (shouldIndex && !active.isEmpty()) {
                    elasticsearchService.indexDocumentStrict(
                            row.seriesId(),
                            row.documentId(),
                            revision,
                            doc.name(),
                            doc.ext(),
                            active);
                    upsert = true;
                } else {
                    List<Long> known =
                            chunkStore.findByDocument(row.documentId()).stream()
                                    .map(Chunk::id)
                                    .toList();
                    elasticsearchService.deleteDocumentStrict(
                            row.seriesId(), row.documentId(), revision, known);
                    upsert = false;
                }
            }
            stateTag = upsert ? "upsert" : "delete";
            Instant now = Instant.now();
            String uuid = null;
            try {
                uuid = elasticsearchService.currentIndexUuid();
            } catch (RuntimeException e) {
                log.warn(
                        "[知识库][ES同步] 读取索引 UUID 失败：seriesId={}，documentId={}，原因={}",
                        row.seriesId(),
                        row.documentId(),
                        truncate(e.getMessage(), 200));
            }
            boolean updated = syncStore.markSynced(row.syncId(), revision, token, uuid, now);
            if (updated) {
                countSync(stateTag, "success", null);
                return new Execution(SyncOutcome.SYNCED, false);
            }
            countSync(stateTag, "stale", null);
            return new Execution(
                    statusOutcome(syncStore.findById(row.syncId())), false);
        } catch (KbEsStaleExecutionException e) {
            stateTag = resolveStateTag(row, stateTag);
            if ("SERIES_STILL_ALIVE".equals(e.code())) {
                boolean deleted =
                        syncStore.deleteClaimed(row.syncId(), row.revision(), token);
                log.info(
                        "[知识库][ES同步] 系列仍存活，放弃系列级删除并修正同步行：seriesId={}，deleted={}",
                        row.seriesId(),
                        deleted);
                countSync(stateTag, "stale", null);
                return new Execution(SyncOutcome.SKIPPED, false);
            }
            Instant now = Instant.now();
            syncStore.releaseLeasePending(
                    row.syncId(),
                    row.revision(),
                    token,
                    row.attempts(),
                    null,
                    null,
                    null,
                    null,
                    now);
            countSync(stateTag, "stale", null);
            log.info(
                    "[知识库][ES同步] 执行过期，释放租约待重领：seriesId={}，documentId={}，code={}",
                    row.seriesId(),
                    row.documentId(),
                    e.code());
            return new Execution(SyncOutcome.PENDING, false);
        } catch (KbEsPermanentException e) {
            stateTag = resolveStateTag(row, stateTag);
            Instant now = Instant.now();
            int attempts = row.attempts() + 1;
            boolean updated =
                    syncStore.markFailed(
                            row.syncId(),
                            row.revision(),
                            token,
                            FailureType.PERMANENT,
                            attempts,
                            e.code(),
                            truncate(e.getMessage(), MAX_ERROR_LENGTH),
                            null,
                            now);
            countSync(stateTag, "failure", "permanent");
            log.warn(
                    "[知识库][ES同步] 永久失败：seriesId={}，documentId={}，revision={}，attempts={}，code={}，error={}",
                    row.seriesId(),
                    row.documentId(),
                    row.revision(),
                    attempts,
                    e.code(),
                    truncate(e.getMessage(), 200));
            if (updated) {
                return new Execution(SyncOutcome.FAILED, false);
            }
            return new Execution(statusOutcome(syncStore.findById(row.syncId())), false);
        } catch (KbEsTransientException e) {
            stateTag = resolveStateTag(row, stateTag);
            Instant now = Instant.now();
            if (e.global()) {
                Instant nextRetryAt = now.plusSeconds(settings.retryBaseSeconds());
                syncStore.releaseLeasePending(
                        row.syncId(),
                        row.revision(),
                        token,
                        row.attempts(),
                        FailureType.TRANSIENT,
                        e.code(),
                        truncate(e.getMessage(), MAX_ERROR_LENGTH),
                        nextRetryAt,
                        now);
                countSync(stateTag, "failure", "transient_global");
                logGlobalTransient(row, e);
                return new Execution(SyncOutcome.PENDING, true);
            }
            int attempts = row.attempts() + 1;
            if (attempts >= settings.maxAttempts()) {
                boolean updated =
                        syncStore.markFailed(
                                row.syncId(),
                                row.revision(),
                                token,
                                FailureType.TRANSIENT,
                                attempts,
                                e.code(),
                                truncate(e.getMessage(), MAX_ERROR_LENGTH),
                                null,
                                now);
                countSync(stateTag, "failure", "transient_local");
                log.warn(
                        "[知识库][ES同步] 瞬时失败达到上限：seriesId={}，documentId={}，revision={}，attempts={}，code={}",
                        row.seriesId(),
                        row.documentId(),
                        row.revision(),
                        attempts,
                        e.code());
                if (updated) {
                    return new Execution(SyncOutcome.FAILED, false);
                }
                return new Execution(statusOutcome(syncStore.findById(row.syncId())), false);
            }
            long backoffSeconds =
                    Math.min(
                            (long) settings.retryBaseSeconds()
                                    * (1L << Math.min(attempts - 1, 30)),
                            settings.retryMaxSeconds());
            Instant nextRetryAt = now.plusSeconds(backoffSeconds);
            syncStore.releaseLeasePending(
                    row.syncId(),
                    row.revision(),
                    token,
                    attempts,
                    FailureType.TRANSIENT,
                    e.code(),
                    truncate(e.getMessage(), MAX_ERROR_LENGTH),
                    nextRetryAt,
                    now);
            countSync(stateTag, "failure", "transient_local");
            log.warn(
                    "[知识库][ES同步] 瞬时失败，按退避重试：seriesId={}，documentId={}，revision={}，attempts={}，code={}，nextRetryAt={}",
                    row.seriesId(),
                    row.documentId(),
                    row.revision(),
                    attempts,
                    e.code(),
                    nextRetryAt);
            return new Execution(SyncOutcome.PENDING, false);
        } catch (RuntimeException e) {
            stateTag = resolveStateTag(row, stateTag);
            Instant now = Instant.now();
            Instant nextRetryAt = now.plusSeconds(settings.retryBaseSeconds());
            try {
                syncStore.releaseLeasePending(
                        row.syncId(),
                        row.revision(),
                        token,
                        row.attempts(),
                        FailureType.TRANSIENT,
                        "UNEXPECTED",
                        truncate(e.getMessage(), MAX_ERROR_LENGTH),
                        nextRetryAt,
                        now);
            } catch (RuntimeException releaseError) {
                log.warn(
                        "[知识库][ES同步] 记录异常失败状态失败：seriesId={}，documentId={}，原因={}",
                        row.seriesId(),
                        row.documentId(),
                        truncate(releaseError.getMessage(), 200));
            }
            countSync(stateTag, "failure", "transient_global");
            logGlobalTransient(row, e);
            return new Execution(SyncOutcome.PENDING, true);
        } finally {
            recordDuration(stateTag, started);
        }
    }

    private String resolveStateTag(EsSyncRow row, String current) {
        if (row.documentId() == 0L) {
            return "delete";
        }
        return "upsert".equals(current) ? "upsert" : "delete";
    }

    private void logGlobalTransient(EsSyncRow row, RuntimeException e) {
        long now = System.currentTimeMillis();
        long last = lastGlobalLogMillis.get();
        if (now - last < GLOBAL_LOG_INTERVAL_MILLIS
                || !lastGlobalLogMillis.compareAndSet(last, now)) {
            return;
        }
        log.warn(
                "[知识库][ES同步] ES 整体不可用或全局瞬时异常，本批提前结束：seriesId={}，documentId={}，code={}，原因={}",
                row.seriesId(),
                row.documentId(),
                e instanceof KbEsTransientException t ? t.code() : "UNEXPECTED",
                truncate(e.getMessage(), 200));
    }

    private static SyncOutcome statusOutcome(Optional<EsSyncRow> rowOpt) {
        if (rowOpt.isEmpty()) {
            return SyncOutcome.SKIPPED;
        }
        SyncStatus status = rowOpt.get().syncStatus();
        return switch (status) {
            case SYNCED -> SyncOutcome.SYNCED;
            case FAILED -> SyncOutcome.FAILED;
            case PROCESSING -> SyncOutcome.PROCESSING;
            case PENDING -> SyncOutcome.PENDING;
        };
    }

    private static void countSync(String state, String outcome, String failureTypeTag) {
        Counter.builder("payroll.kb.es.sync")
                .description("ES 索引补偿同步次数")
                .tags(
                        "state",
                        state,
                        "outcome",
                        outcome,
                        "failure_type",
                        failureTypeTag == null ? "none" : failureTypeTag)
                .register(Metrics.globalRegistry)
                .increment();
    }

    private static void recordDuration(String state, long startedNanos) {
        long millis = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
        TIMERS.computeIfAbsent(
                        state,
                        key ->
                                Timer.builder("payroll.kb.es.sync.duration")
                                        .description("ES 索引补偿单行同步耗时")
                                        .publishPercentileHistogram()
                                        .tag("state", key)
                                        .register(Metrics.globalRegistry))
                .record(Duration.ofMillis(millis));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
