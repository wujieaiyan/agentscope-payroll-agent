package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.jobs.JobLeases;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.SeriesStatus;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.DesiredState;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.EsSyncRow;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.FailureType;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.SyncStatus;
import io.agentscope.examples.payroll.kb.KbEsSyncReconciler.ReconcileSummary;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.agentscope.examples.payroll.kb.KbModels.Series;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** ES 索引对账（规格 §5.5）：差异发现、入队修复、游标限流与已删系列残留清理。 */
@Tag("integration")
class KbEsSyncReconcilerTest {

    private PayrollDatabase database;
    private PayrollMappers mappers;
    private KbSeriesStore seriesStore;
    private KbDocumentStore documentStore;
    private KbChunkStore chunkStore;
    private KbEsSyncStore syncStore;
    private KbElasticsearchService es;
    private JobLeases.Lease lease;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("kb-es-reconcile-" + UUID.randomUUID());
        mappers = PayrollMappers.forDatabase(database);
        seriesStore = mappers.kbSeriesStore();
        documentStore = mappers.kbDocumentStore();
        chunkStore = mappers.kbChunkStore();
        syncStore = mappers.kbEsSyncStore();
        es = mock(KbElasticsearchService.class);
        when(es.enabled()).thenReturn(true);
        when(es.currentIndexUuid()).thenReturn("uuid-new");
        when(es.countDocumentChunksBySeries(anyLong())).thenReturn(Map.of());
        lease = new JobLeases(null, false, "test-node", 60).tryAcquire("kb.es-reconcile");
    }

    @Test
    @DisplayName("发现漏索引、计数漂移与 ES 多余文档并分别登记修复")
    void enqueuesMissingCountMismatchAndExtra() {
        long seriesId = seedSeries("对账库");
        long docA = seedDocument(seriesId, "缺失.pdf", DocStatus.READY);
        seedChunk(seriesId, docA, "ACTIVE");
        seedChunk(seriesId, docA, "ACTIVE");
        long docB = seedDocument(seriesId, "漂移.pdf", DocStatus.READY);
        seedChunk(seriesId, docB, "ACTIVE");
        long extraDoc = 8801L;
        when(es.countDocumentChunksBySeries(seriesId))
                .thenReturn(Map.of(docB, 5L, extraDoc, 2L));
        KbEsSyncReconciler reconciler = reconciler(settings(2));

        ReconcileSummary summary = reconciler.reconcileSeries(seriesId);

        assertTrue(summary.enabled());
        assertEquals(1, summary.seriesProcessed());
        assertEquals(1, summary.missing());
        assertEquals(1, summary.countMismatch());
        assertEquals(1, summary.extra());
        assertEquals(3, summary.enqueued());
        assertEquals(0, summary.errors());
        assertRow(seriesId, docA, DesiredState.UPSERT, SyncStatus.PENDING);
        assertRow(seriesId, docB, DesiredState.UPSERT, SyncStatus.PENDING);
        assertRow(seriesId, extraDoc, DesiredState.DELETE, SyncStatus.PENDING);
        assertTrue(syncStore.findByTarget(seriesId, 0L).isEmpty());
        assertNotNull(reconciler.lastSeriesReconcileAt(seriesId));
    }

    @Test
    @DisplayName("索引 UUID 变化时重排全部期望文档并删除 ES 中的多余文档")
    void uuidChangeRequeuesExpectedAndDeletesExtras() {
        long seriesId = seedSeries("重建库");
        long docA = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        seedChunk(seriesId, docA, "ACTIVE");
        Instant now = Instant.now();
        EsSyncRow row =
                syncStore.markDirty(seriesId, docA, DesiredState.UPSERT, now).orElseThrow();
        assertTrue(syncStore.claim(row.syncId(), 1L, "tok", now, now.plusSeconds(60), true));
        assertTrue(syncStore.markSynced(row.syncId(), 1L, "tok", "uuid-old", now));
        long staleDoc = 8802L;
        when(es.countDocumentChunksBySeries(seriesId))
                .thenReturn(Map.of(docA, 1L, staleDoc, 2L));
        KbEsSyncReconciler reconciler = reconciler(settings(2));

        ReconcileSummary summary = reconciler.reconcileSeries(seriesId);

        assertEquals(1, summary.uuidChanged());
        assertEquals(1, summary.extra());
        assertEquals(2, summary.enqueued());
        assertEquals(0, summary.missing());
        assertEquals(0, summary.countMismatch());
        EsSyncRow refreshed = syncStore.findByTarget(seriesId, docA).orElseThrow();
        assertEquals(DesiredState.UPSERT, refreshed.desiredState());
        assertEquals(SyncStatus.PENDING, refreshed.syncStatus());
        assertEquals(2L, refreshed.revision());
        assertRow(seriesId, staleDoc, DesiredState.DELETE, SyncStatus.PENDING);
    }

    @Test
    @DisplayName("已删系列残留只登记一次系列级删除，在途行存在时不重复登记")
    void seriesResidueEnqueuesSeriesDeleteOnce() {
        long staleSeries = 950L;
        long cleanSeries = 951L;
        when(es.countDocumentChunksBySeries(staleSeries)).thenReturn(Map.of(10L, 2L));
        when(es.countDocumentChunksBySeries(cleanSeries)).thenReturn(Map.of());
        KbEsSyncReconciler reconciler = reconciler(settings(2));

        ReconcileSummary first = reconciler.reconcileSeries(staleSeries);

        assertEquals(1, first.seriesStale());
        assertEquals(1, first.enqueued());
        EsSyncRow row = syncStore.findByTarget(staleSeries, 0L).orElseThrow();
        assertEquals(DesiredState.DELETE, row.desiredState());
        assertEquals(SyncStatus.PENDING, row.syncStatus());
        assertEquals(1L, row.revision());

        ReconcileSummary second = reconciler.reconcileSeries(staleSeries);
        assertEquals(0, second.seriesStale());
        assertEquals(0, second.enqueued());
        assertEquals(1L, syncStore.findByTarget(staleSeries, 0L).orElseThrow().revision());

        ReconcileSummary clean = reconciler.reconcileSeries(cleanSeries);
        assertEquals(0, clean.seriesStale());
        assertEquals(0, clean.enqueued());
        assertTrue(syncStore.findByTarget(cleanSeries, 0L).isEmpty());
    }

    @Test
    @DisplayName("对账不重置失败行；冷却期已过的瞬时失败由冷却规则重新入队")
    void failedRowsAreNotResetByReconcile() {
        long seriesId = seedSeries("失败库");
        Instant now = Instant.now();
        Instant old = now.minus(Duration.ofMinutes(61));
        long permanentDoc = seedDocument(seriesId, "永久.pdf", DocStatus.READY);
        seedChunk(seriesId, permanentDoc, "ACTIVE");
        seedFailedRow(
                seriesId, permanentDoc, FailureType.PERMANENT, "MAPPING", now.minusSeconds(30));
        long recentTransientDoc = seedDocument(seriesId, "近期瞬时.pdf", DocStatus.READY);
        seedChunk(seriesId, recentTransientDoc, "ACTIVE");
        seedFailedRow(
                seriesId, recentTransientDoc, FailureType.TRANSIENT, "HTTP_500", now.minusSeconds(30));
        long oldTransientDoc = seedDocument(seriesId, "过期瞬时.pdf", DocStatus.READY);
        seedChunk(seriesId, oldTransientDoc, "ACTIVE");
        seedFailedRow(seriesId, oldTransientDoc, FailureType.TRANSIENT, "HTTP_500", old);
        KbEsSyncReconciler reconciler = reconciler(settings(2));

        ReconcileSummary summary = reconciler.reconcileSeries(seriesId);

        assertEquals(3, summary.missing());
        assertEquals(0, summary.enqueued());
        EsSyncRow permanent = syncStore.findByTarget(seriesId, permanentDoc).orElseThrow();
        assertEquals(SyncStatus.FAILED, permanent.syncStatus());
        assertEquals(FailureType.PERMANENT, permanent.failureType());
        EsSyncRow recent = syncStore.findByTarget(seriesId, recentTransientDoc).orElseThrow();
        assertEquals(SyncStatus.FAILED, recent.syncStatus());
        assertEquals(FailureType.TRANSIENT, recent.failureType());
        EsSyncRow requeued = syncStore.findByTarget(seriesId, oldTransientDoc).orElseThrow();
        assertEquals(SyncStatus.PENDING, requeued.syncStatus());
        assertEquals(0, requeued.attempts());
        assertNull(requeued.failureType());
    }

    @Test
    @DisplayName("定时对账按 max-series 游标推进，处理完后从头绕回覆盖")
    void cursorLimitAdvancesAndWraps() {
        long s1 = seedSeries("游标一");
        long s2 = seedSeries("游标二");
        long s3 = seedSeries("游标三");
        KbEsSyncReconciler reconciler = reconciler(settings(2));

        ReconcileSummary first = reconciler.reconcileDue(lease);
        assertEquals(2, first.seriesProcessed());
        assertEquals(s2, reconciler.cursor());

        ReconcileSummary second = reconciler.reconcileDue(lease);
        assertEquals(1, second.seriesProcessed());
        assertEquals(s3, reconciler.cursor());

        ReconcileSummary third = reconciler.reconcileDue(lease);
        assertEquals(2, third.seriesProcessed());
        assertEquals(s2, reconciler.cursor());
        assertNotNull(reconciler.lastReconcileAt());
        assertTrue(s1 > 0L);
    }

    @Test
    @DisplayName("定时对账巡检已删系列残留并登记系列级删除")
    void duePassScansDeletedSeriesResidue() {
        long liveSeries = seedSeries("存活库");
        long deletedSeries = 960L;
        syncStore.markDirty(deletedSeries, 5L, DesiredState.UPSERT, Instant.now());
        when(es.countDocumentChunksBySeries(deletedSeries)).thenReturn(Map.of(5L, 2L));
        KbEsSyncReconciler reconciler = reconciler(settings(2));

        ReconcileSummary summary = reconciler.reconcileDue(lease);

        assertEquals(2, summary.seriesProcessed());
        assertEquals(1, summary.seriesStale());
        assertEquals(1, summary.enqueued());
        EsSyncRow row = syncStore.findByTarget(deletedSeries, 0L).orElseThrow();
        assertEquals(DesiredState.DELETE, row.desiredState());
        assertEquals(SyncStatus.PENDING, row.syncStatus());
        assertTrue(syncStore.findByTarget(liveSeries, 0L).isEmpty());
    }

    @Test
    @DisplayName("手动对账不推进定时游标并记录系列对账时间")
    void manualReconcileDoesNotMoveCursor() {
        long s1 = seedSeries("游标一");
        long s2 = seedSeries("游标二");
        long s3 = seedSeries("游标三");
        KbEsSyncReconciler reconciler = reconciler(settings(2));
        reconciler.reconcileDue(lease);
        assertEquals(s2, reconciler.cursor());

        ReconcileSummary manual = reconciler.reconcileSeries(s3);

        assertEquals(1, manual.seriesProcessed());
        assertEquals(s2, reconciler.cursor());
        assertNotNull(reconciler.lastSeriesReconcileAt(s3));
        assertTrue(s1 > 0L);
    }

    private void seedFailedRow(
            long seriesId, long documentId, FailureType type, String code, Instant at) {
        EsSyncRow row =
                syncStore
                        .markDirty(seriesId, documentId, DesiredState.UPSERT, at)
                        .orElseThrow();
        assertTrue(syncStore.claim(row.syncId(), 1L, "tok", at, at.plusSeconds(60), true));
        assertTrue(
                syncStore.markFailed(
                        row.syncId(), 1L, "tok", type, 1, code, "boom", null, at));
    }

    private void assertRow(
            long seriesId, long documentId, DesiredState desired, SyncStatus status) {
        EsSyncRow row = syncStore.findByTarget(seriesId, documentId).orElseThrow();
        assertEquals(desired, row.desiredState());
        assertEquals(status, row.syncStatus());
    }

    private KbEsSyncReconciler reconciler(KbEsSyncSettings settings) {
        return new KbEsSyncReconciler(
                seriesStore, documentStore, chunkStore, syncStore, es, settings);
    }

    private KbEsSyncSettings settings(int reconcileMaxSeries) {
        return new KbEsSyncSettings(
                true, true, false, 15, 20, 60, 3, 30, 1800, 10, reconcileMaxSeries, 60, 7);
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

    private long seedDocument(long seriesId, String name, DocStatus status) {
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
                                "sha-" + name,
                                "kb/2026/" + name,
                                null,
                                null,
                                status,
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

    private long seedChunk(long seriesId, long documentId, String status) {
        return chunkStore.insert(
                new Chunk(
                        0L,
                        seriesId,
                        documentId,
                        null,
                        ChunkLevel.SINGLE,
                        0,
                        "text-" + documentId,
                        "hash-" + UUID.randomUUID(),
                        1,
                        0,
                        4,
                        1,
                        null,
                        null,
                        null,
                        null,
                        null,
                        status,
                        Instant.now()));
    }
}
