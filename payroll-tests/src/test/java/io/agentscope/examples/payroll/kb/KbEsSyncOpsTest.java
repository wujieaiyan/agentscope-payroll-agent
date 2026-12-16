package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.KbRole;
import io.agentscope.examples.payroll.kb.KbEnums.SeriesStatus;
import io.agentscope.examples.payroll.kb.KbEnums.SubjectType;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.DesiredState;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.EsSyncRow;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.FailureType;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.SyncStatus;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.agentscope.examples.payroll.kb.KbModels.Series;
import io.agentscope.examples.payroll.service.AuditService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** ES 索引同步运维服务（规格 §5.5）：权限、审计、摘要/总览与重试对账。 */
@Tag("integration")
class KbEsSyncOpsTest {

    private static final String LONG_ERROR = "x".repeat(320);

    private PayrollDatabase database;
    private PayrollMappers mappers;
    private KbSeriesStore seriesStore;
    private KbDocumentStore documentStore;
    private KbChunkStore chunkStore;
    private KbMemberStore memberStore;
    private KbEsSyncStore syncStore;
    private KbElasticsearchService es;
    private KbEsSyncService syncService;
    private AuditService audit;
    private KbPermissionService permissions;
    private KbEsSyncSettings settings;
    private KbEsSyncReconciler reconciler;
    private KbEsSyncOpsService ops;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("kb-es-ops-" + UUID.randomUUID());
        mappers = PayrollMappers.forDatabase(database);
        seriesStore = mappers.kbSeriesStore();
        documentStore = mappers.kbDocumentStore();
        chunkStore = mappers.kbChunkStore();
        memberStore = mappers.kbMemberStore();
        syncStore = mappers.kbEsSyncStore();
        es = mock(KbElasticsearchService.class);
        when(es.enabled()).thenReturn(true);
        when(es.available()).thenReturn(true);
        when(es.currentIndexUuid()).thenReturn("uuid-ops");
        when(es.countDocumentChunksBySeries(anyLong())).thenReturn(Map.of());
        syncService = mock(KbEsSyncService.class);
        when(syncService.hasUnsynced(anyLong())).thenReturn(false);
        audit = mock(AuditService.class);
        permissions = new KbPermissionService(seriesStore, memberStore);
        settings = settings(true, true);
        reconciler =
                new KbEsSyncReconciler(
                        seriesStore, documentStore, chunkStore, syncStore, es, settings);
        ops =
                new KbEsSyncOpsService(
                        permissions,
                        seriesStore,
                        syncStore,
                        syncService,
                        settings,
                        es,
                        reconciler,
                        audit);
    }

    @Test
    @DisplayName("摘要按角色返回计数、失败样本截断与 es_usable")
    void summaryReportsCountsFailuresAndUsableFlag() {
        long seriesId = seedSeries("运维库");
        memberStore.upsert(seriesId, SubjectType.USER, 101L, KbRole.READER, 7L);
        long docPending = seedDocument(seriesId, "pending.pdf");
        long docProcessing = seedDocument(seriesId, "processing.pdf");
        long docSynced = seedDocument(seriesId, "synced.pdf");
        long docTransient = seedDocument(seriesId, "transient.pdf");
        long docPermanent = seedDocument(seriesId, "permanent.pdf");
        Instant now = Instant.now();
        syncStore.markDirty(seriesId, docPending, DesiredState.UPSERT, now);
        EsSyncRow processing =
                syncStore.markDirty(seriesId, docProcessing, DesiredState.UPSERT, now).orElseThrow();
        assertTrue(
                syncStore.claim(
                        processing.syncId(), processing.revision(), "tok-p", now, now.plusSeconds(60), true));
        EsSyncRow synced =
                syncStore.markDirty(seriesId, docSynced, DesiredState.UPSERT, now).orElseThrow();
        assertTrue(
                syncStore.claim(
                        synced.syncId(), synced.revision(), "tok-s", now, now.plusSeconds(60), true));
        assertTrue(syncStore.markSynced(synced.syncId(), synced.revision(), "tok-s", "uuid-ops", now));
        EsSyncRow transientRow =
                syncStore.markDirty(seriesId, docTransient, DesiredState.UPSERT, now).orElseThrow();
        assertTrue(
                syncStore.claim(
                        transientRow.syncId(),
                        transientRow.revision(),
                        "tok-t",
                        now,
                        now.plusSeconds(60),
                        true));
        assertTrue(
                syncStore.markFailed(
                        transientRow.syncId(),
                        transientRow.revision(),
                        "tok-t",
                        FailureType.TRANSIENT,
                        3,
                        "ES_TRANSIENT_LOCAL",
                        LONG_ERROR,
                        null,
                        now));
        EsSyncRow permanentRow =
                syncStore.markDirty(seriesId, docPermanent, DesiredState.UPSERT, now).orElseThrow();
        assertTrue(
                syncStore.claim(
                        permanentRow.syncId(),
                        permanentRow.revision(),
                        "tok-x",
                        now,
                        now.plusSeconds(60),
                        true));
        assertTrue(
                syncStore.markFailed(
                        permanentRow.syncId(),
                        permanentRow.revision(),
                        "tok-x",
                        FailureType.PERMANENT,
                        1,
                        "ES_PERMANENT",
                        "bad mapping",
                        null,
                        now));
        AuthUser reader = user(101L, "reader");

        Map<String, Object> summary = ops.summary(seriesId, reader);

        assertEquals(seriesId, summary.get("series_id"));
        assertEquals("READER", summary.get("role"));
        assertEquals(Boolean.TRUE, summary.get("es_enabled"));
        assertEquals(Boolean.TRUE, summary.get("es_available"));
        assertEquals(Boolean.TRUE, summary.get("es_sync_enabled"));
        assertEquals(Boolean.TRUE, summary.get("es_usable"));
        Map<?, ?> statusCounts = (Map<?, ?>) summary.get("status_counts");
        assertEquals(1L, ((Number) statusCounts.get("PENDING")).longValue());
        assertEquals(1L, ((Number) statusCounts.get("PROCESSING")).longValue());
        assertEquals(1L, ((Number) statusCounts.get("SYNCED")).longValue());
        assertEquals(2L, ((Number) statusCounts.get("FAILED")).longValue());
        Map<?, ?> failedByType = (Map<?, ?>) summary.get("failed_by_type");
        assertEquals(1L, ((Number) failedByType.get("PERMANENT")).longValue());
        assertEquals(1L, ((Number) failedByType.get("TRANSIENT")).longValue());
        assertEquals(2, summary.get("pending"));
        assertEquals(2, summary.get("failed"));
        assertNotNull(summary.get("last_synced_at"));
        List<?> failures = (List<?>) summary.get("failures");
        assertEquals(2, failures.size());
        boolean sawTruncated = false;
        for (Object item : failures) {
            Map<?, ?> row = (Map<?, ?>) item;
            String error = (String) row.get("last_error");
            assertNotNull(error);
            assertTrue(error.length() <= 200, "错误信息未截断：" + error.length());
            if (LONG_ERROR.startsWith(error)) {
                sawTruncated = true;
                assertEquals(200, error.length());
            }
        }
        assertTrue(sawTruncated);

        when(syncService.hasUnsynced(seriesId)).thenReturn(true);
        Map<String, Object> pendingSummary = ops.summary(seriesId, reader);
        assertEquals(Boolean.FALSE, pendingSummary.get("es_usable"));

        when(es.available()).thenReturn(false);
        when(syncService.hasUnsynced(seriesId)).thenReturn(false);
        Map<String, Object> unavailable = ops.summary(seriesId, reader);
        assertEquals(Boolean.FALSE, unavailable.get("es_usable"));
    }

    @Test
    @DisplayName("对账需 ADMIN，重试需 EDITOR，均写审计；重试把失败行重置为 PENDING")
    void permissionsAuditAndRetryRequeuesFailedRows() {
        long seriesId = seedSeries("权限库");
        memberStore.upsert(seriesId, SubjectType.USER, 101L, KbRole.READER, 7L);
        memberStore.upsert(seriesId, SubjectType.USER, 102L, KbRole.EDITOR, 7L);
        memberStore.upsert(seriesId, SubjectType.USER, 103L, KbRole.ADMIN, 7L);
        long docId = seedDocument(seriesId, "failed.pdf");
        seedFailedRow(seriesId, docId, FailureType.PERMANENT);
        AuthUser reader = user(101L, "reader");
        AuthUser editor = user(102L, "editor");
        AuthUser admin = user(103L, "admin");

        assertThrows(PayrollForbiddenException.class, () -> ops.summary(seriesId, user(199L, "outsider")));
        assertThrows(PayrollForbiddenException.class, () -> ops.reconcile(seriesId, reader));
        assertThrows(PayrollForbiddenException.class, () -> ops.reconcile(seriesId, editor));
        assertThrows(PayrollForbiddenException.class, () -> ops.retry(seriesId, reader));

        Map<String, Object> retried = ops.retry(seriesId, editor);
        assertEquals(seriesId, retried.get("series_id"));
        assertEquals(Boolean.TRUE, retried.get("enabled"));
        assertEquals(1, retried.get("requeued"));
        EsSyncRow row = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.PENDING, row.syncStatus());
        assertEquals(0, row.attempts());
        assertNull(row.failureType());
        assertNull(row.lastError());
        verify(syncService).refreshGauges();
        verify(audit)
                .record(eq("kb.es.retry"), eq("kb_series"), eq(String.valueOf(seriesId)), isNull(), any());

        Map<String, Object> reconciled = ops.reconcile(seriesId, admin);
        assertEquals(seriesId, reconciled.get("series_id"));
        assertEquals(Boolean.TRUE, reconciled.get("enabled"));
        assertEquals(1, reconciled.get("series_processed"));
        verify(audit)
                .record(
                        eq("kb.es.reconcile"),
                        eq("kb_series"),
                        eq(String.valueOf(seriesId)),
                        isNull(),
                        any());

        KbEsSyncOpsService disabledOps = opsWith(settings(false, true));
        Map<String, Object> disabledRetry = disabledOps.retry(seriesId, editor);
        assertEquals(Boolean.FALSE, disabledRetry.get("enabled"));
        assertEquals(0, disabledRetry.get("requeued"));

        Map<String, Object> systemReconcile = ops.reconcile(seriesId, AuthUser.system());
        assertEquals(Boolean.TRUE, systemReconcile.get("enabled"));
    }

    @Test
    @DisplayName("总览仅平台管理员可见，聚合失败系列与检索降级计数")
    void overviewPlatformAdminOnlyAndAggregates() {
        long seriesId = seedSeries("总览库");
        memberStore.upsert(seriesId, SubjectType.USER, 101L, KbRole.OWNER, 7L);
        long docId = seedDocument(seriesId, "failed.pdf");
        seedFailedRow(seriesId, docId, FailureType.PERMANENT);
        AuthUser owner = user(101L, "owner");

        assertThrows(PayrollForbiddenException.class, () -> ops.overview(owner));

        Map<String, Object> overview = ops.overview(AuthUser.system());

        assertEquals(Boolean.TRUE, overview.get("es_enabled"));
        assertEquals(Boolean.TRUE, overview.get("es_available"));
        assertEquals(Boolean.TRUE, overview.get("es_sync_enabled"));
        Map<?, ?> statusCounts = (Map<?, ?>) overview.get("status_counts");
        assertEquals(1L, ((Number) statusCounts.get("FAILED")).longValue());
        assertEquals(1, overview.get("failed"));
        List<?> topFailing = (List<?>) overview.get("top_failing_series");
        assertEquals(1, topFailing.size());
        Map<?, ?> top = (Map<?, ?>) topFailing.get(0);
        assertEquals(seriesId, top.get("series_id"));
        assertEquals(1L, ((Number) top.get("permanent_count")).longValue());
        assertEquals(0L, ((Number) top.get("transient_count")).longValue());
        Map<?, ?> fallback = (Map<?, ?>) overview.get("retrieval_fallback");
        assertTrue(fallback.containsKey("ES_DISABLED"));
        assertTrue(fallback.containsKey("ES_UNAVAILABLE"));
        assertTrue(fallback.containsKey("ES_SYNC_PENDING"));
        assertEquals(0L, ((Number) overview.get("reconcile_cursor")).longValue());
        assertEquals(10, overview.get("reconcile_interval_minutes"));
        assertEquals(200, overview.get("reconcile_max_series"));
        List<?> samples = (List<?>) overview.get("failure_samples");
        assertEquals(1, samples.size());
        Map<?, ?> sample = (Map<?, ?>) samples.get(0);
        assertEquals(seriesId, sample.get("series_id"));
        assertEquals(docId, sample.get("document_id"));
        assertEquals("PERMANENT", sample.get("failure_type"));
        assertNotNull(sample.get("last_error"));
    }

    @Test
    @DisplayName("不存在或已软删的系列返回业务异常")
    void missingOrDeletedSeriesRejected() {
        AuthUser system = AuthUser.system();
        PayrollException missing =
                assertThrows(PayrollException.class, () -> ops.summary(999_999L, system));
        assertEquals("知识库不存在或已删除", missing.getMessage());
        long seriesId = seedSeries("已删库");
        seriesStore.softDelete(seriesId);
        assertThrows(PayrollException.class, () -> ops.summary(seriesId, system));
        assertThrows(PayrollException.class, () -> ops.reconcile(seriesId, system));
        assertThrows(PayrollException.class, () -> ops.retry(seriesId, system));
        verify(audit, never()).record(any(), any(), any(), any(), any());
    }

    private KbEsSyncOpsService opsWith(KbEsSyncSettings custom) {
        return new KbEsSyncOpsService(
                permissions,
                seriesStore,
                syncStore,
                syncService,
                custom,
                es,
                new KbEsSyncReconciler(
                        seriesStore, documentStore, chunkStore, syncStore, es, custom),
                audit);
    }

    private static KbEsSyncSettings settings(boolean esEnabled, boolean enabled) {
        return new KbEsSyncSettings(
                esEnabled, enabled, false, 15, 20, 60, 3, 30, 1800, 10, 200, 60, 7);
    }

    private static AuthUser user(long id, String username) {
        return new AuthUser(
                id, username, username, "USER", "普通用户", null, null, Set.of("kb:read"));
    }

    private long seedSeries(String name) {
        return seriesStore
                .insert(
                        new Series(
                                0L,
                                name,
                                "",
                                1L,
                                7L,
                                IndexStrategy.HYBRID,
                                SeriesStatus.ACTIVE,
                                null,
                                0,
                                0,
                                0,
                                0L,
                                1L,
                                null,
                                null,
                                null))
                .id();
    }

    private long seedDocument(long seriesId, String name) {
        return documentStore
                .insert(
                        new Document(
                                0L,
                                seriesId,
                                0L,
                                name,
                                "pdf",
                                "application/pdf",
                                1024L,
                                "sha-" + name + "-" + UUID.randomUUID(),
                                "kb/2026/" + UUID.randomUUID(),
                                null,
                                null,
                                DocStatus.READY,
                                null,
                                null,
                                0,
                                null,
                                7L,
                                1L,
                                null,
                                null,
                                null))
                .id();
    }

    private void seedFailedRow(long seriesId, long docId, FailureType type) {
        Instant now = Instant.now();
        EsSyncRow row =
                syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, now).orElseThrow();
        assertTrue(
                syncStore.claim(
                        row.syncId(),
                        row.revision(),
                        "tok",
                        now,
                        now.plusSeconds(60),
                        true));
        assertTrue(
                syncStore.markFailed(
                        row.syncId(),
                        row.revision(),
                        "tok",
                        type,
                        3,
                        type == FailureType.PERMANENT ? "ES_PERMANENT" : "ES_TRANSIENT_LOCAL",
                        "boom",
                        null,
                        now));
    }
}
