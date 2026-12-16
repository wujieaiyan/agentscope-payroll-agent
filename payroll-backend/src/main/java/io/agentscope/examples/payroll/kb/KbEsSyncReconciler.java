package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.jobs.JobLeases;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.DesiredState;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.EsSyncRow;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.SyncStatus;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.agentscope.examples.payroll.kb.KbModels.Series;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * ES 索引对账（规格 §5.5）：比对 MySQL 有效分块计数与 ES 聚合计数，发现漏索引/残留/计数漂移/
 * 索引重建后按文档级或系列级入队修复；游标按 {@code reconcile-max-series} 限流，重启从头覆盖。
 */
@Service
public class KbEsSyncReconciler {

    private static final Logger log = LoggerFactory.getLogger(KbEsSyncReconciler.class);

    public record ReconcileSummary(
            boolean enabled,
            int seriesProcessed,
            int enqueued,
            int missing,
            int extra,
            int countMismatch,
            int uuidChanged,
            int seriesStale,
            int errors) {

        public Map<String, Object> asMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("enabled", enabled);
            map.put("series_processed", seriesProcessed);
            map.put("enqueued", enqueued);
            map.put("missing", missing);
            map.put("extra", extra);
            map.put("count_mismatch", countMismatch);
            map.put("uuid_changed", uuidChanged);
            map.put("series_stale", seriesStale);
            map.put("errors", errors);
            return map;
        }

        static ReconcileSummary disabled() {
            return new ReconcileSummary(false, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    private static final class Counters {
        boolean enabled = true;
        int seriesProcessed;
        int enqueued;
        int missing;
        int extra;
        int countMismatch;
        int uuidChanged;
        int seriesStale;
        int errors;

        ReconcileSummary summary() {
            return new ReconcileSummary(
                    enabled,
                    seriesProcessed,
                    enqueued,
                    missing,
                    extra,
                    countMismatch,
                    uuidChanged,
                    seriesStale,
                    errors);
        }
    }

    private final KbSeriesStore seriesStore;
    private final KbDocumentStore documentStore;
    private final KbChunkStore chunkStore;
    private final KbEsSyncStore syncStore;
    private final KbElasticsearchService elasticsearchService;
    private final KbEsSyncSettings settings;
    private final AtomicLong cursorSeriesId = new AtomicLong(0);
    private final ConcurrentHashMap<Long, Instant> seriesReconcileTimes = new ConcurrentHashMap<>();
    private volatile Instant lastReconcileAt;

    public KbEsSyncReconciler(
            KbSeriesStore seriesStore,
            KbDocumentStore documentStore,
            KbChunkStore chunkStore,
            KbEsSyncStore syncStore,
            KbElasticsearchService elasticsearchService,
            KbEsSyncSettings settings) {
        this.seriesStore = seriesStore;
        this.documentStore = documentStore;
        this.chunkStore = chunkStore;
        this.syncStore = syncStore;
        this.elasticsearchService = elasticsearchService;
        this.settings = settings;
    }

    public Instant lastReconcileAt() {
        return lastReconcileAt;
    }

    public long cursor() {
        return cursorSeriesId.get();
    }

    public Instant lastSeriesReconcileAt(long seriesId) {
        return seriesReconcileTimes.get(seriesId);
    }

    /** 定时对账入口：在 {@code kb.es-reconcile} 租约下按游标处理一批未删除系列并巡检已删系列残留。 */
    public ReconcileSummary reconcileDue(JobLeases.Lease lease) {
        if (!settings.writesEnabled()) {
            return ReconcileSummary.disabled();
        }
        Instant now = Instant.now();
        Counters counters = new Counters();
        String currentUuid;
        try {
            currentUuid = elasticsearchService.currentIndexUuid();
        } catch (RuntimeException e) {
            counters.errors++;
            lastReconcileAt = Instant.now();
            log.warn(
                    "[知识库][ES对账] 读取索引 UUID 失败，本轮跳过：{}", truncate(e.getMessage(), 200));
            return counters.summary();
        }
        List<Long> liveIds =
                seriesStore.findAll().stream().map(Series::id).sorted().toList();
        Set<Long> liveSet = new HashSet<>(liveIds);
        int maxSeries = settings.reconcileMaxSeries();
        long after = cursorSeriesId.get();
        List<Long> batch =
                liveIds.stream().filter(id -> id > after).limit(maxSeries).toList();
        if (batch.isEmpty() && after != 0L && !liveIds.isEmpty()) {
            batch = liveIds.stream().filter(id -> id > 0L).limit(maxSeries).toList();
        }
        long lastProcessed = after;
        boolean aborted = false;
        for (Long seriesId : batch) {
            if (lease != null
                    && counters.seriesProcessed > 0
                    && counters.seriesProcessed % 10 == 0
                    && !lease.renew()) {
                log.warn("[知识库][ES对账] 租约续期失败，中止本轮：cursor={}", lastProcessed);
                aborted = true;
                break;
            }
            if (reconcileOne(seriesId, now, currentUuid, counters)) {
                lastProcessed = seriesId;
                counters.seriesProcessed++;
                aborted = true;
                break;
            }
            lastProcessed = seriesId;
            counters.seriesProcessed++;
        }
        if (!batch.isEmpty() && lastProcessed > 0L) {
            cursorSeriesId.set(lastProcessed);
        }
        if (!aborted) {
            List<Long> staleIds =
                    syncStore.findAllSeriesIdsWithRows().stream()
                            .filter(id -> !liveSet.contains(id))
                            .sorted()
                            .toList();
            int checked = 0;
            for (Long seriesId : staleIds) {
                if (checked >= maxSeries) {
                    break;
                }
                if (lease != null && checked > 0 && checked % 10 == 0 && !lease.renew()) {
                    break;
                }
                checked++;
                if (reconcileOne(seriesId, now, currentUuid, counters)) {
                    counters.seriesProcessed++;
                    break;
                }
                counters.seriesProcessed++;
            }
        }
        lastReconcileAt = Instant.now();
        logSummary(counters);
        return counters.summary();
    }

    /** 手动对账单个系列：不推进定时游标，差异修复与定时对账同一套规则。 */
    public ReconcileSummary reconcileSeries(long seriesId) {
        if (!settings.writesEnabled()) {
            return ReconcileSummary.disabled();
        }
        Instant now = Instant.now();
        Counters counters = new Counters();
        String currentUuid;
        try {
            currentUuid = elasticsearchService.currentIndexUuid();
        } catch (RuntimeException e) {
            counters.errors++;
            lastReconcileAt = Instant.now();
            log.warn(
                    "[知识库][ES对账] 手动对账读取索引 UUID 失败：seriesId={}，原因={}",
                    seriesId,
                    truncate(e.getMessage(), 200));
            return counters.summary();
        }
        reconcileOne(seriesId, now, currentUuid, counters);
        counters.seriesProcessed = 1;
        lastReconcileAt = Instant.now();
        logSummary(counters);
        return counters.summary();
    }

    /** 对账单个系列；返回 true 表示遇到全局 ES 瞬时故障，调用方应中止本批。 */
    private boolean reconcileOne(
            long seriesId, Instant now, String currentUuid, Counters counters) {
        try {
            Optional<Series> seriesOpt = seriesStore.findById(seriesId, false);
            if (seriesOpt.isEmpty()) {
                reconcileDeletedSeries(seriesId, now, counters);
            } else {
                reconcileLiveSeries(seriesId, now, currentUuid, counters);
            }
            seriesReconcileTimes.put(seriesId, now);
            return false;
        } catch (RuntimeException e) {
            counters.errors++;
            log.warn(
                    "[知识库][ES对账] 系列对账失败：seriesId={}，原因={}",
                    seriesId,
                    truncate(e.getMessage(), 200));
            return e instanceof KbEsTransientException transientError && transientError.global();
        }
    }

    private void reconcileLiveSeries(
            long seriesId, Instant now, String currentUuid, Counters counters) {
        syncStore.requeueTransientFailedBefore(
                seriesId, now.minus(Duration.ofMinutes(settings.failedRetryMinutes())), now);
        Map<Long, EsSyncRow> rowByDoc = new HashMap<>();
        String recordedUuid = null;
        Instant recordedAt = null;
        for (EsSyncRow row : syncStore.findBySeries(seriesId)) {
            if (row.documentId() > 0L) {
                rowByDoc.put(row.documentId(), row);
            }
            if (row.indexUuid() != null && !row.indexUuid().isBlank()) {
                Instant at = row.lastSyncedAt() == null ? Instant.EPOCH : row.lastSyncedAt();
                if (recordedAt == null || at.isAfter(recordedAt)) {
                    recordedAt = at;
                    recordedUuid = row.indexUuid();
                }
            }
        }
        Map<Long, Long> activeCounts =
                chunkStore.countActiveIndexableByDocumentForSeries(seriesId);
        Map<Long, Long> expected = new LinkedHashMap<>();
        for (Document doc : documentStore.findReadyBySeries(seriesId)) {
            Long count = activeCounts.get(doc.id());
            if (count != null && count > 0L) {
                expected.put(doc.id(), count);
            }
        }
        Map<Long, Long> esCounts = elasticsearchService.countDocumentChunksBySeries(seriesId);
        boolean uuidChanged =
                recordedUuid != null
                        && currentUuid != null
                        && !recordedUuid.equals(currentUuid);
        if (uuidChanged) {
            counters.uuidChanged++;
            countMismatch("uuid");
            for (Long docId : expected.keySet()) {
                if (enqueue(seriesId, docId, DesiredState.UPSERT, now, rowByDoc)) {
                    counters.enqueued++;
                }
            }
            for (Long docId : esCounts.keySet()) {
                if (!expected.containsKey(docId)) {
                    counters.extra++;
                    countMismatch("extra");
                    if (enqueue(seriesId, docId, DesiredState.DELETE, now, rowByDoc)) {
                        counters.enqueued++;
                    }
                }
            }
            return;
        }
        for (Map.Entry<Long, Long> entry : expected.entrySet()) {
            long docId = entry.getKey();
            long expectedCount = entry.getValue();
            long actual = esCounts.getOrDefault(docId, 0L);
            if (actual == 0L) {
                counters.missing++;
                countMismatch("missing");
                if (enqueue(seriesId, docId, DesiredState.UPSERT, now, rowByDoc)) {
                    counters.enqueued++;
                }
            } else if (actual != expectedCount) {
                counters.countMismatch++;
                countMismatch("count");
                if (enqueue(seriesId, docId, DesiredState.UPSERT, now, rowByDoc)) {
                    counters.enqueued++;
                }
            }
        }
        for (Long docId : esCounts.keySet()) {
            if (!expected.containsKey(docId)) {
                counters.extra++;
                countMismatch("extra");
                if (enqueue(seriesId, docId, DesiredState.DELETE, now, rowByDoc)) {
                    counters.enqueued++;
                }
            }
        }
    }

    /** 已删/不存在系列：仅在 ES 仍有残留分块且无在途/失败系列级行时登记系列级删除。 */
    private void reconcileDeletedSeries(long seriesId, Instant now, Counters counters) {
        for (EsSyncRow row : syncStore.findBySeries(seriesId)) {
            if (row.documentId() == 0L
                    && (row.syncStatus() == SyncStatus.PENDING
                            || row.syncStatus() == SyncStatus.PROCESSING
                            || row.syncStatus() == SyncStatus.FAILED)) {
                return;
            }
        }
        Map<Long, Long> esCounts = elasticsearchService.countDocumentChunksBySeries(seriesId);
        if (esCounts.isEmpty()) {
            return;
        }
        syncStore.markDirty(seriesId, 0L, DesiredState.DELETE, now);
        counters.seriesStale++;
        counters.enqueued++;
        countMismatch("series_stale");
    }

    /**
     * 差异登记：PENDING/PROCESSING 不重置；FAILED 不自动重置（TRANSIENT 已按冷却期由
     * {@code requeueTransientFailedBefore} 提前转 PENDING，PERMANENT 永不自动重置）。
     */
    private boolean enqueue(
            long seriesId,
            long documentId,
            DesiredState desiredState,
            Instant now,
            Map<Long, EsSyncRow> rowByDoc) {
        EsSyncRow existing = rowByDoc.get(documentId);
        if (existing != null) {
            SyncStatus status = existing.syncStatus();
            if (status == SyncStatus.PENDING
                    || status == SyncStatus.PROCESSING
                    || status == SyncStatus.FAILED) {
                return false;
            }
        }
        Optional<EsSyncRow> updated =
                syncStore.markDirty(seriesId, documentId, desiredState, now);
        updated.ifPresent(row -> rowByDoc.put(documentId, row));
        return true;
    }

    private static void countMismatch(String kind) {
        Metrics.counter("payroll.kb.es.reconcile.mismatch", "kind", kind).increment();
    }

    private static void logSummary(Counters counters) {
        log.info(
                "[知识库][ES对账] 完成：series={}，enqueued={}，missing={}，extra={}，count={}，uuid={}，series_stale={}，errors={}",
                counters.seriesProcessed,
                counters.enqueued,
                counters.missing,
                counters.extra,
                counters.countMismatch,
                counters.uuidChanged,
                counters.seriesStale,
                counters.errors);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
