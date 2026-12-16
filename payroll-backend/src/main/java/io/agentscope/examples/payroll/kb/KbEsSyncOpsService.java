package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbEsSyncMapper.FailureSampleRow;
import io.agentscope.examples.payroll.db.mapper.KbEsSyncMapper.FailedSeriesRow;
import io.agentscope.examples.payroll.db.mapper.KbEsSyncMapper.SeriesSyncStatsRow;
import io.agentscope.examples.payroll.db.mapper.KbEsSyncMapper.StatusCountRow;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.kb.KbEsSyncReconciler.ReconcileSummary;
import io.agentscope.examples.payroll.service.AuditService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** ES 索引同步的运维查询与手动动作：系列摘要、手动对账、失败重试、全局总览（规格 §5.5）。 */
@Service
public class KbEsSyncOpsService {

    private static final int ERROR_PREVIEW_LIMIT = 200;

    private final KbPermissionService permissionService;
    private final KbSeriesStore seriesStore;
    private final KbEsSyncStore syncStore;
    private final KbEsSyncService syncService;
    private final KbEsSyncSettings settings;
    private final KbElasticsearchService elasticsearchService;
    private final KbEsSyncReconciler reconciler;
    private final AuditService auditService;

    public KbEsSyncOpsService(
            KbPermissionService permissionService,
            KbSeriesStore seriesStore,
            KbEsSyncStore syncStore,
            KbEsSyncService syncService,
            KbEsSyncSettings settings,
            KbElasticsearchService elasticsearchService,
            KbEsSyncReconciler reconciler,
            AuditService auditService) {
        this.permissionService = permissionService;
        this.seriesStore = seriesStore;
        this.syncStore = syncStore;
        this.syncService = syncService;
        this.settings = settings;
        this.elasticsearchService = elasticsearchService;
        this.reconciler = reconciler;
        this.auditService = auditService;
    }

    public Map<String, Object> summary(long seriesId, AuthUser user) {
        String role = permissionService.requireRead(seriesId, user).name();
        requireLiveSeries(seriesId);
        Map<String, Object> statusCounts = emptyStatusCounts();
        Map<String, Object> failedByType = emptyFailedByType();
        for (StatusCountRow row : syncStore.countStatus(seriesId)) {
            accumulate(statusCounts, failedByType, row);
        }
        SeriesSyncStatsRow stats = syncStore.seriesSyncStats(seriesId);
        boolean esEnabled = elasticsearchService.enabled();
        boolean esAvailable = elasticsearchService.available();
        boolean esSyncEnabled = settings.writesEnabled();
        boolean esUsable = esEnabled && esAvailable && !syncService.hasUnsynced(seriesId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("series_id", seriesId);
        result.put("role", role);
        result.put("es_enabled", esEnabled);
        result.put("es_available", esAvailable);
        result.put("es_sync_enabled", esSyncEnabled);
        result.put("es_usable", esUsable);
        result.put("status_counts", statusCounts);
        result.put("failed_by_type", failedByType);
        result.put(
                "pending",
                ((Number) statusCounts.get("PENDING")).intValue()
                        + ((Number) statusCounts.get("PROCESSING")).intValue());
        result.put(
                "failed",
                ((Number) failedByType.get("PERMANENT")).intValue()
                        + ((Number) failedByType.get("TRANSIENT")).intValue());
        result.put("last_synced_at", iso(stats.lastSyncedAt()));
        result.put("last_updated_at", iso(stats.lastUpdatedAt()));
        result.put("next_due_at", iso(stats.nextDueAt()));
        result.put("last_reconcile_at", iso(lastReconcileFor(seriesId)));
        result.put("failures", failureSamples(syncStore.failureSamples(seriesId, 5)));
        return result;
    }

    public Map<String, Object> overview(AuthUser user) {
        if (!permissionService.platformAdmin(user)) {
            throw new PayrollForbiddenException("仅平台管理员可查看知识库索引同步总览");
        }
        Map<String, Object> statusCounts = emptyStatusCounts();
        Map<String, Object> failedByType = emptyFailedByType();
        for (StatusCountRow row : syncStore.countStatus(null)) {
            accumulate(statusCounts, failedByType, row);
        }
        List<Map<String, Object>> topFailing = new ArrayList<>();
        for (FailedSeriesRow row : syncStore.failedSeriesTop(10)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("series_id", row.seriesId());
            item.put("permanent_count", row.permanentCount());
            item.put("transient_count", row.transientCount());
            item.put("failed_count", row.failedCount());
            topFailing.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        boolean esEnabled = elasticsearchService.enabled();
        result.put("es_enabled", esEnabled);
        result.put("es_available", elasticsearchService.available());
        result.put("es_sync_enabled", settings.writesEnabled());
        result.put("status_counts", statusCounts);
        result.put("failed_by_type", failedByType);
        result.put(
                "pending",
                ((Number) statusCounts.get("PENDING")).intValue()
                        + ((Number) statusCounts.get("PROCESSING")).intValue());
        result.put(
                "failed",
                ((Number) failedByType.get("PERMANENT")).intValue()
                        + ((Number) failedByType.get("TRANSIENT")).intValue());
        result.put("top_failing_series", topFailing);
        result.put("last_reconcile_at", iso(reconciler.lastReconcileAt()));
        result.put("reconcile_cursor", reconciler.cursor());
        result.put("reconcile_interval_minutes", settings.reconcileIntervalMinutes());
        result.put("reconcile_max_series", settings.reconcileMaxSeries());
        result.put("retrieval_fallback", fallbackCounts());
        result.put("failure_samples", failureSamples(syncStore.failureSamples(null, 10)));
        return result;
    }

    public Map<String, Object> reconcile(long seriesId, AuthUser user) {
        permissionService.requireAdmin(seriesId, user);
        requireLiveSeries(seriesId);
        ReconcileSummary summary = reconciler.reconcileSeries(seriesId);
        Map<String, Object> result = summary.asMap();
        result.put("series_id", seriesId);
        auditService.record(
                "kb.es.reconcile", "kb_series", String.valueOf(seriesId), null, result);
        return result;
    }

    public Map<String, Object> retry(long seriesId, AuthUser user) {
        permissionService.requireMaintain(seriesId, user);
        requireLiveSeries(seriesId);
        int requeued = 0;
        if (settings.writesEnabled()) {
            requeued = syncStore.requeueFailedBySeries(seriesId, Instant.now());
            syncService.refreshGauges();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("series_id", seriesId);
        result.put("enabled", settings.writesEnabled());
        result.put("requeued", requeued);
        auditService.record(
                "kb.es.retry", "kb_series", String.valueOf(seriesId), null, result);
        return result;
    }

    private KbModels.Series requireLiveSeries(long seriesId) {
        return seriesStore
                .findById(seriesId, false)
                .orElseThrow(() -> new PayrollException("知识库不存在或已删除"));
    }

    private Instant lastReconcileFor(long seriesId) {
        Instant perSeries = reconciler.lastSeriesReconcileAt(seriesId);
        return perSeries != null ? perSeries : reconciler.lastReconcileAt();
    }

    private static Map<String, Object> emptyStatusCounts() {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("PENDING", 0);
        counts.put("PROCESSING", 0);
        counts.put("SYNCED", 0);
        counts.put("FAILED", 0);
        return counts;
    }

    private static Map<String, Object> emptyFailedByType() {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("PERMANENT", 0);
        counts.put("TRANSIENT", 0);
        return counts;
    }

    private static void accumulate(
            Map<String, Object> statusCounts,
            Map<String, Object> failedByType,
            StatusCountRow row) {
        String status = row.syncStatus() == null ? "" : row.syncStatus().toUpperCase();
        if (statusCounts.containsKey(status)) {
            statusCounts.put(status, ((Number) statusCounts.get(status)).intValue() + row.count());
        }
        if ("FAILED".equals(status)) {
            String failure =
                    row.failureType() == null ? "TRANSIENT" : row.failureType().toUpperCase();
            if ("PERMANENT".equals(failure)) {
                failedByType.put(
                        "PERMANENT",
                        ((Number) failedByType.get("PERMANENT")).intValue() + row.count());
            } else {
                failedByType.put(
                        "TRANSIENT",
                        ((Number) failedByType.get("TRANSIENT")).intValue() + row.count());
            }
        }
    }

    private static Map<String, Long> fallbackCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("ES_DISABLED", 0L);
        counts.put("ES_UNAVAILABLE", 0L);
        counts.put("ES_SYNC_PENDING", 0L);
        for (Counter counter :
                Metrics.globalRegistry.find("payroll.kb.es.retrieval.fallback").counters()) {
            String reason = counter.getId().getTag("reason");
            if (reason != null) {
                counts.merge(reason, (long) counter.count(), Long::sum);
            }
        }
        return counts;
    }

    private static List<Map<String, Object>> failureSamples(List<FailureSampleRow> rows) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (FailureSampleRow row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("series_id", row.seriesId());
            item.put("document_id", row.documentId());
            item.put("failure_type", row.failureType());
            item.put("last_error_code", row.lastErrorCode());
            item.put("last_error", truncate(row.lastError(), ERROR_PREVIEW_LIMIT));
            result.add(item);
        }
        return result;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    private static String iso(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
