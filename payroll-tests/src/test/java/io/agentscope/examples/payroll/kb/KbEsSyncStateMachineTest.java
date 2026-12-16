package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.jobs.JobLeases;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.SeriesStatus;
import io.agentscope.examples.payroll.kb.KbEnums.TaskStatus;
import io.agentscope.examples.payroll.kb.KbEnums.TaskType;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.DesiredState;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.EsSyncRow;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.FailureType;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.SyncStatus;
import io.agentscope.examples.payroll.kb.KbEsSyncService.SyncOutcome;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.agentscope.examples.payroll.kb.KbModels.IngestTask;
import io.agentscope.examples.payroll.kb.KbModels.Series;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** ES 索引补偿状态机（规格 §5.4）与写路径期望状态登记（§5.3）。 */
@Tag("integration")
class KbEsSyncStateMachineTest {

    private PayrollDatabase database;
    private PayrollMappers mappers;
    private KbDocumentStore documentStore;
    private KbChunkStore chunkStore;
    private KbSeriesStore seriesStore;
    private KbEsSyncStore syncStore;
    private KbElasticsearchService es;
    private KbEsSyncSettings settings;
    private KbEsSyncService service;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("kb-es-sync-" + UUID.randomUUID());
        mappers = PayrollMappers.forDatabase(database);
        documentStore = mappers.kbDocumentStore();
        chunkStore = mappers.kbChunkStore();
        seriesStore = mappers.kbSeriesStore();
        syncStore = mappers.kbEsSyncStore();
        es = mock(KbElasticsearchService.class);
        when(es.enabled()).thenReturn(true);
        when(es.currentIndexUuid()).thenReturn("uuid-1");
        settings = settings(true);
        service =
                new KbEsSyncService(
                        syncStore, documentStore, chunkStore, seriesStore, es, settings);
    }

    @Test
    @DisplayName("syncNow 写入 READY 文档并 CAS 标记 SYNCED")
    void syncNowIndexesReadyDocumentAndMarksSynced() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        long chunkId = seedChunk(seriesId, docId, "ACTIVE");
        syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now());

        SyncOutcome outcome = service.syncNow(seriesId, docId);

        assertEquals(SyncOutcome.SYNCED, outcome);
        verify(es)
                .indexDocumentStrict(
                        eq(seriesId),
                        eq(docId),
                        eq(1L),
                        eq("制度.pdf"),
                        eq("pdf"),
                        argThatListOf(chunkId));
        verify(es, never()).deleteDocumentStrict(eq(seriesId), eq(docId), eq(1L), anyCollection());
        EsSyncRow row = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.SYNCED, row.syncStatus());
        assertEquals(1L, row.syncedRevision());
        assertEquals("uuid-1", row.indexUuid());
        assertNotNull(row.lastSyncedAt());
        assertEquals(0, row.attempts());
        assertFalse(service.hasUnsynced(seriesId));
    }

    @Test
    @DisplayName("文档非 READY 或无有效分块时退化为按已知分块 ID 删除")
    void fallsBackToDeleteWhenDocumentNotIndexable() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "草稿.pdf", DocStatus.READY);
        long inactiveChunk = seedChunk(seriesId, docId, "INACTIVE");
        syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now());

        SyncOutcome outcome = service.syncNow(seriesId, docId);

        assertEquals(SyncOutcome.SYNCED, outcome);
        verify(es).deleteDocumentStrict(seriesId, docId, 1L, List.of(inactiveChunk));
        verify(es, never()).indexDocumentStrict(
                eq(seriesId), eq(docId), eq(1L), eq("草稿.pdf"), eq("pdf"), anyList());
        EsSyncRow row = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.SYNCED, row.syncStatus());
    }

    @Test
    @DisplayName("本地瞬时失败按指数退避重试，达到 maxAttempts 后转永久 FAILED")
    void localTransientBacksOffThenFailsAtMaxAttempts() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        seedChunk(seriesId, docId, "ACTIVE");
        syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now());
        when(es.indexDocumentStrict(
                        eq(seriesId), eq(docId), eq(1L), eq("制度.pdf"), eq("pdf"), anyList()))
                .thenThrow(new KbEsTransientException("HTTP_429", false));

        assertEquals(SyncOutcome.PENDING, service.syncNow(seriesId, docId));
        EsSyncRow first = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.PENDING, first.syncStatus());
        assertEquals(1, first.attempts());
        assertEquals(FailureType.TRANSIENT, first.failureType());
        assertEquals("HTTP_429", first.lastErrorCode());
        assertNull(first.leaseToken());
        assertNotNull(first.nextRetryAt());
        assertTrue(first.nextRetryAt().isAfter(Instant.now().plusSeconds(20)));
        assertTrue(first.nextRetryAt().isBefore(Instant.now().plusSeconds(40)));
        assertTrue(service.hasUnsynced(seriesId));

        assertEquals(SyncOutcome.PENDING, service.syncNow(seriesId, docId));
        EsSyncRow second = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(2, second.attempts());
        assertTrue(second.nextRetryAt().isAfter(Instant.now().plusSeconds(45)));
        assertTrue(second.nextRetryAt().isBefore(Instant.now().plusSeconds(75)));

        assertEquals(SyncOutcome.FAILED, service.syncNow(seriesId, docId));
        EsSyncRow third = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.FAILED, third.syncStatus());
        assertEquals(FailureType.TRANSIENT, third.failureType());
        assertEquals(3, third.attempts());
        assertNull(third.nextRetryAt());
        assertTrue(service.hasUnsynced(seriesId));
    }

    @Test
    @DisplayName("全局瞬时故障释放租约不计 attempts，并通知 worker 提前结束本批")
    void globalTransientReleasesWithoutCountingAttempts() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        seedChunk(seriesId, docId, "ACTIVE");
        syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now());
        when(es.indexDocumentStrict(
                        eq(seriesId), eq(docId), eq(1L), eq("制度.pdf"), eq("pdf"), anyList()))
                .thenThrow(new KbEsTransientException("cluster_block_exception", true));
        EsSyncRow pending = syncStore.findByTarget(seriesId, docId).orElseThrow();

        boolean continueBatch = service.processDueRow(pending);

        assertFalse(continueBatch);
        EsSyncRow row = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.PENDING, row.syncStatus());
        assertEquals(0, row.attempts());
        assertEquals(FailureType.TRANSIENT, row.failureType());
        assertEquals("cluster_block_exception", row.lastErrorCode());
        assertNotNull(row.nextRetryAt());
        assertTrue(service.hasUnsynced(seriesId));
    }

    @Test
    @DisplayName("永久失败直接落 FAILED/PERMANENT 不安排重试")
    void permanentFailureMarksFailedPermanent() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        seedChunk(seriesId, docId, "ACTIVE");
        syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now());
        when(es.indexDocumentStrict(
                        eq(seriesId), eq(docId), eq(1L), eq("制度.pdf"), eq("pdf"), anyList()))
                .thenThrow(new KbEsPermanentException("ES_PERMANENT"));

        SyncOutcome outcome = service.syncNow(seriesId, docId);

        assertEquals(SyncOutcome.FAILED, outcome);
        EsSyncRow row = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.FAILED, row.syncStatus());
        assertEquals(FailureType.PERMANENT, row.failureType());
        assertEquals(1, row.attempts());
        assertEquals("ES_PERMANENT", row.lastErrorCode());
        assertNull(row.nextRetryAt());
        assertTrue(service.hasUnsynced(seriesId));
    }

    @Test
    @DisplayName("未过期租约阻止重复认领，syncNow 返回 PROCESSING 且不调用 ES")
    void activeLeasePreventsDoubleExecution() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        seedChunk(seriesId, docId, "ACTIVE");
        EsSyncRow row =
                syncStore
                        .markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now())
                        .orElseThrow();
        Instant now = Instant.now();
        assertTrue(
                syncStore.claim(
                        row.syncId(), row.revision(), "other-token", now, now.plusSeconds(60), true));

        assertEquals(SyncOutcome.PROCESSING, service.syncNow(seriesId, docId));
        assertTrue(service.processDueRow(row));
        verifyNoInteractions(es);
    }

    @Test
    @DisplayName("过期 PROCESSING 租约可被 worker 重新认领并完成")
    void expiredLeaseIsReclaimed() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        long chunkId = seedChunk(seriesId, docId, "ACTIVE");
        EsSyncRow row =
                syncStore
                        .markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now())
                        .orElseThrow();
        Instant now = Instant.now();
        assertTrue(
                syncStore.claim(
                        row.syncId(),
                        row.revision(),
                        "stale-token",
                        now,
                        now.minusSeconds(5),
                        true));
        List<EsSyncRow> due = syncStore.findDue(Instant.now(), 10);
        assertEquals(1, due.size());
        assertEquals(row.syncId(), due.get(0).syncId());

        assertTrue(service.processDueRow(due.get(0)));

        EsSyncRow done = syncStore.findById(row.syncId()).orElseThrow();
        assertEquals(SyncStatus.SYNCED, done.syncStatus());
        verify(es)
                .indexDocumentStrict(
                        eq(seriesId),
                        eq(docId),
                        eq(1L),
                        eq("制度.pdf"),
                        eq("pdf"),
                        argThatListOf(chunkId));
    }

    @Test
    @DisplayName("在途租约下变更保留租约并递增 revision，旧 CAS 回写失败")
    void markDirtyDuringActiveLeaseBumpsRevisionAndInvalidatesCas() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        EsSyncRow row =
                syncStore
                        .markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now())
                        .orElseThrow();
        Instant now = Instant.now();
        assertTrue(
                syncStore.claim(
                        row.syncId(),
                        row.revision(),
                        "tok",
                        now,
                        now.plusSeconds(60),
                        true));

        EsSyncRow dirty =
                syncStore
                        .markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now())
                        .orElseThrow();

        assertEquals(2L, dirty.revision());
        assertEquals(SyncStatus.PROCESSING, dirty.syncStatus());
        assertEquals("tok", dirty.leaseToken());
        assertFalse(syncStore.markSynced(row.syncId(), 1L, "tok", "uuid-1", Instant.now()));
        assertFalse(syncStore.markSynced(row.syncId(), 2L, "wrong", "uuid-1", Instant.now()));
        assertTrue(syncStore.markSynced(row.syncId(), 2L, "tok", "uuid-1", Instant.now()));
    }

    @Test
    @DisplayName("过期租约下登记期望状态会重置为 PENDING/attempts=0 并清空租约")
    void markDirtyWithExpiredLeaseResetsRow() {
        long seriesId = seedSeries("制度库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        EsSyncRow row =
                syncStore
                        .markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now())
                        .orElseThrow();
        Instant now = Instant.now();
        assertTrue(
                syncStore.claim(
                        row.syncId(),
                        row.revision(),
                        "stale",
                        now,
                        now.minusSeconds(5),
                        true));

        EsSyncRow reset =
                syncStore
                        .markDirty(seriesId, docId, DesiredState.DELETE, Instant.now())
                        .orElseThrow();

        assertEquals(2L, reset.revision());
        assertEquals(DesiredState.DELETE, reset.desiredState());
        assertEquals(SyncStatus.PENDING, reset.syncStatus());
        assertEquals(0, reset.attempts());
        assertNull(reset.leaseToken());
        assertNull(reset.leaseUntil());
    }

    @Test
    @DisplayName("系列仍存活时放弃系列级删除并删掉认领行")
    void seriesStillAliveAbortsSeriesDelete() {
        long seriesId = seedSeries("制度库");
        syncStore.markDirty(seriesId, 0L, DesiredState.DELETE, Instant.now());

        assertEquals(SyncOutcome.SKIPPED, service.syncNow(seriesId, 0L));

        verify(es, never()).deleteSeriesStrict(seriesId);
        assertTrue(syncStore.findByTarget(seriesId, 0L).isEmpty());
        assertFalse(service.hasUnsynced(seriesId));
    }

    @Test
    @DisplayName("系列已删除时执行系列级删除并标记 SYNCED")
    void deletedSeriesDeletesInEsAndMarksSynced() {
        long seriesId = seedSeries("制度库");
        seriesStore.softDelete(seriesId);
        syncStore.markDirty(seriesId, 0L, DesiredState.DELETE, Instant.now());

        assertEquals(SyncOutcome.SYNCED, service.syncNow(seriesId, 0L));

        verify(es).deleteSeriesStrict(seriesId);
        EsSyncRow row = syncStore.findByTarget(seriesId, 0L).orElseThrow();
        assertEquals(SyncStatus.SYNCED, row.syncStatus());
        assertEquals("uuid-1", row.indexUuid());
    }

    @Test
    @DisplayName("清理只删除超过保留期的 SYNCED 行，保留 FAILED 行")
    void cleanupSyncedKeepsFailedRows() {
        Instant now = Instant.now();
        Instant old = now.minus(Duration.ofDays(30));
        long syncedSeries = 901L;
        long syncedDoc = 911L;
        EsSyncRow synced =
                syncStore
                        .markDirty(syncedSeries, syncedDoc, DesiredState.UPSERT, old)
                        .orElseThrow();
        assertTrue(syncStore.claim(synced.syncId(), 1L, "tok", old, old.plusSeconds(60), true));
        assertTrue(syncStore.markSynced(synced.syncId(), 1L, "tok", "uuid-old", old));

        long failedSeries = 902L;
        long failedDoc = 912L;
        EsSyncRow failed =
                syncStore
                        .markDirty(failedSeries, failedDoc, DesiredState.UPSERT, old)
                        .orElseThrow();
        assertTrue(syncStore.claim(failed.syncId(), 1L, "tok", old, old.plusSeconds(60), true));
        assertTrue(
                syncStore.markFailed(
                        failed.syncId(),
                        1L,
                        "tok",
                        FailureType.TRANSIENT,
                        3,
                        "HTTP_500",
                        "boom",
                        null,
                        old));

        int cleaned = service.cleanupSynced(now);

        assertEquals(1, cleaned);
        assertTrue(syncStore.findByTarget(syncedSeries, syncedDoc).isEmpty());
        EsSyncRow kept = syncStore.findByTarget(failedSeries, failedDoc).orElseThrow();
        assertEquals(SyncStatus.FAILED, kept.syncStatus());
        assertEquals(FailureType.TRANSIENT, kept.failureType());
    }

    @Test
    @DisplayName("写路径事务方法同事务登记期望状态；关闭补偿时不写同步表")
    void indexStateTxRegistersDesiredState() {
        long seriesId = seedSeries("事务库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.PARSING);
        long chunkId = seedChunk(seriesId, docId, "ACTIVE");
        KbIndexStateTx tx = indexStateTx(settings);
        IngestTask draft =
                new IngestTask(
                        0L,
                        seriesId,
                        docId,
                        TaskType.INGEST,
                        TaskStatus.QUEUED,
                        10,
                        "QUEUED",
                        0,
                        null,
                        null,
                        UUID.randomUUID().toString(),
                        "{}",
                        null,
                        null,
                        null,
                        7L,
                        null,
                        null,
                        null,
                        null);

        IngestTask task = tx.queueIngest(draft);
        EsSyncRow queued = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(SyncStatus.PENDING, queued.syncStatus());
        assertEquals(DesiredState.DELETE, queued.desiredState());
        assertEquals(1L, queued.revision());
        assertEquals(DocStatus.PENDING, documentStore.findById(docId).orElseThrow().status());
        assertEquals("INACTIVE", chunkStore.findById(chunkId).orElseThrow().status());

        tx.ingestSucceeded(task.id(), docId, seriesId, 1, 100L, 1, 1L, 1L);
        EsSyncRow upsert = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(DesiredState.UPSERT, upsert.desiredState());
        assertEquals(2L, upsert.revision());
        assertEquals(SyncStatus.PENDING, upsert.syncStatus());
        assertEquals(DocStatus.READY, documentStore.findById(docId).orElseThrow().status());

        tx.disableDocument(docId, seriesId);
        EsSyncRow disabled = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(DesiredState.DELETE, disabled.desiredState());
        assertEquals(3L, disabled.revision());
        assertEquals(DocStatus.DISABLED, documentStore.findById(docId).orElseThrow().status());
        assertEquals("INACTIVE", chunkStore.findById(chunkId).orElseThrow().status());

        tx.enableDocument(docId, seriesId);
        EsSyncRow enabled = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(DesiredState.UPSERT, enabled.desiredState());
        assertEquals(4L, enabled.revision());
        assertEquals("ACTIVE", chunkStore.findById(chunkId).orElseThrow().status());

        tx.deleteDocumentState(docId, seriesId, null);
        EsSyncRow deleted = syncStore.findByTarget(seriesId, docId).orElseThrow();
        assertEquals(DesiredState.DELETE, deleted.desiredState());
        assertEquals(5L, deleted.revision());
        assertNotNull(documentStore.findById(docId).orElseThrow().deletedAt());
        assertTrue(chunkStore.findByDocument(docId).isEmpty());

        long otherSeries = seedSeries("关闭补偿库");
        long otherDoc = seedDocument(otherSeries, "另一份.pdf", DocStatus.READY);
        long otherChunk = seedChunk(otherSeries, otherDoc, "ACTIVE");
        KbIndexStateTx disabledTx = indexStateTx(settings(false));
        disabledTx.disableDocument(otherDoc, otherSeries);
        assertEquals(
                DocStatus.DISABLED, documentStore.findById(otherDoc).orElseThrow().status());
        assertEquals("INACTIVE", chunkStore.findById(otherChunk).orElseThrow().status());
        assertTrue(syncStore.findBySeries(otherSeries).isEmpty());
    }

    @Test
    @DisplayName("删除系列时清理文档级同步行并登记系列级删除")
    void deleteSeriesStateKeepsOnlySeriesLevelDelete() {
        long seriesId = seedSeries("待删除库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        seedChunk(seriesId, docId, "ACTIVE");
        syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now());
        KbIndexStateTx tx = indexStateTx(settings);

        tx.deleteSeriesState(seriesId);

        assertTrue(seriesStore.findById(seriesId, false).isEmpty());
        assertNotNull(seriesStore.findById(seriesId, true).orElseThrow().deletedAt());
        List<EsSyncRow> rows = syncStore.findBySeries(seriesId);
        assertEquals(1, rows.size());
        assertEquals(0L, rows.get(0).documentId());
        assertEquals(DesiredState.DELETE, rows.get(0).desiredState());
        assertEquals(SyncStatus.PENDING, rows.get(0).syncStatus());
        assertTrue(chunkStore.findByDocument(docId).isEmpty());
    }

    @Test
    @DisplayName("worker 重新入队冷却后的瞬时失败、清理历史行并跳过永久失败")
    void workerRequeuesTransientAndSkipsPermanent() {
        long seriesId = seedSeries("补偿库");
        long transientDoc = seedDocument(seriesId, "瞬时.pdf", DocStatus.READY);
        seedChunk(seriesId, transientDoc, "ACTIVE");
        long permanentDoc = seedDocument(seriesId, "永久.pdf", DocStatus.READY);
        seedChunk(seriesId, permanentDoc, "ACTIVE");
        Instant old = Instant.now().minus(Duration.ofMinutes(61));
        EsSyncRow transientRow =
                syncStore
                        .markDirty(seriesId, transientDoc, DesiredState.UPSERT, old)
                        .orElseThrow();
        assertTrue(
                syncStore.claim(
                        transientRow.syncId(), 1L, "tok", old, old.plusSeconds(60), true));
        assertTrue(
                syncStore.markFailed(
                        transientRow.syncId(),
                        1L,
                        "tok",
                        FailureType.TRANSIENT,
                        3,
                        "HTTP_500",
                        "boom",
                        null,
                        old));
        EsSyncRow permanentRow =
                syncStore
                        .markDirty(seriesId, permanentDoc, DesiredState.UPSERT, old)
                        .orElseThrow();
        assertTrue(
                syncStore.claim(
                        permanentRow.syncId(), 1L, "tok", old, old.plusSeconds(60), true));
        assertTrue(
                syncStore.markFailed(
                        permanentRow.syncId(),
                        1L,
                        "tok",
                        FailureType.PERMANENT,
                        1,
                        "MAPPING",
                        "bad",
                        null,
                        old));

        KbEsSyncWorker worker =
                new KbEsSyncWorker(
                        syncStore,
                        service,
                        settings,
                        new JobLeases(null, false, "test-node", 60));
        worker.tick();

        EsSyncRow transientAfter = syncStore.findById(transientRow.syncId()).orElseThrow();
        assertEquals(SyncStatus.SYNCED, transientAfter.syncStatus());
        assertEquals(0, transientAfter.attempts());
        EsSyncRow permanentAfter = syncStore.findById(permanentRow.syncId()).orElseThrow();
        assertEquals(SyncStatus.FAILED, permanentAfter.syncStatus());
        assertEquals(FailureType.PERMANENT, permanentAfter.failureType());
        verify(es, times(1))
                .indexDocumentStrict(
                        eq(seriesId),
                        eq(transientDoc),
                        eq(1L),
                        eq("瞬时.pdf"),
                        eq("pdf"),
                        anyList());
        verify(es, never())
                .indexDocumentStrict(
                        eq(seriesId),
                        eq(permanentDoc),
                        anyLong(),
                        anyString(),
                        anyString(),
                        anyList());
    }

    @Test
    @DisplayName("全局瞬时故障时本轮提前结束，后续行保持未处理")
    void workerStopsBatchOnGlobalFailure() {
        long seriesId = seedSeries("补偿库");
        long firstDoc = seedDocument(seriesId, "先.pdf", DocStatus.READY);
        seedChunk(seriesId, firstDoc, "ACTIVE");
        long secondDoc = seedDocument(seriesId, "后.pdf", DocStatus.READY);
        seedChunk(seriesId, secondDoc, "ACTIVE");
        syncStore.markDirty(
                seriesId, firstDoc, DesiredState.UPSERT, Instant.now().minusSeconds(5));
        syncStore.markDirty(seriesId, secondDoc, DesiredState.UPSERT, Instant.now());
        when(es.indexDocumentStrict(
                        eq(seriesId), eq(firstDoc), eq(1L), eq("先.pdf"), eq("pdf"), anyList()))
                .thenThrow(new KbEsTransientException("cluster_block_exception", true));

        KbEsSyncWorker worker =
                new KbEsSyncWorker(
                        syncStore,
                        service,
                        settings,
                        new JobLeases(null, false, "test-node", 60));
        worker.tick();

        EsSyncRow first = syncStore.findByTarget(seriesId, firstDoc).orElseThrow();
        assertEquals(SyncStatus.PENDING, first.syncStatus());
        assertEquals("cluster_block_exception", first.lastErrorCode());
        EsSyncRow second = syncStore.findByTarget(seriesId, secondDoc).orElseThrow();
        assertEquals(SyncStatus.PENDING, second.syncStatus());
        assertNull(second.lastErrorCode());
        verify(es, times(1))
                .indexDocumentStrict(
                        anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyList());
    }

    @Test
    @DisplayName("数据库任务租约被其他节点持有时 worker 不执行")
    void workerRespectsDatabaseJobLease() {
        long seriesId = seedSeries("租约库");
        long docId = seedDocument(seriesId, "制度.pdf", DocStatus.READY);
        seedChunk(seriesId, docId, "ACTIVE");
        syncStore.markDirty(seriesId, docId, DesiredState.UPSERT, Instant.now());
        var leaseStore = mappers.jobLeaseStore();
        assertTrue(leaseStore.tryAcquire("kb.es-sync", "other-owner", 60));
        KbEsSyncWorker worker =
                new KbEsSyncWorker(
                        syncStore,
                        service,
                        settings,
                        new JobLeases(leaseStore, true, "node-a", 60));

        worker.tick();

        assertEquals(
                SyncStatus.PENDING,
                syncStore.findByTarget(seriesId, docId).orElseThrow().syncStatus());
        verify(es, never())
                .indexDocumentStrict(
                        anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyList());

        leaseStore.release("kb.es-sync", "other-owner");
        worker.tick();

        assertEquals(
                SyncStatus.SYNCED,
                syncStore.findByTarget(seriesId, docId).orElseThrow().syncStatus());
        verify(es, times(1))
                .indexDocumentStrict(
                        eq(seriesId), eq(docId), eq(1L), eq("制度.pdf"), eq("pdf"), anyList());
    }

    private static List<Chunk> argThatListOf(long chunkId) {
        return org.mockito.ArgumentMatchers.argThat(
                list -> list != null && list.size() == 1 && list.get(0).id() == chunkId);
    }

    private KbEsSyncSettings settings(boolean esEnabled) {
        return new KbEsSyncSettings(
                esEnabled, true, false, 15, 20, 60, 3, 30, 1800, 10, 200, 60, 7);
    }

    private KbIndexStateTx indexStateTx(KbEsSyncSettings syncSettings) {
        return new KbIndexStateTx(
                documentStore,
                chunkStore,
                mappers.kbTagStore(),
                mappers.kbFaqStore(),
                mappers.kbTaskStore(),
                mappers.kbMemberStore(),
                mappers.kbConfigStore(),
                mappers.kbDirectoryStore(),
                seriesStore,
                syncStore,
                syncSettings);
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
                        "hash-" + documentId,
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
