package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.kb.KbEsSyncModels.DesiredState;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.agentscope.examples.payroll.kb.KbModels.IngestTask;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 知识库写路径的单一事务边界：DB 状态动作与 {@code kb_es_sync} 期望状态登记同事务提交。
 *
 * <p>只做数据库读写；ES 调用、线程池提交、文件删除与审计都在事务外由调用方执行。
 */
@Service
public class KbIndexStateTx {

    private final KbDocumentStore documentStore;
    private final KbChunkStore chunkStore;
    private final KbTagStore tagStore;
    private final KbFaqStore faqStore;
    private final KbTaskStore taskStore;
    private final KbMemberStore memberStore;
    private final KbConfigStore configStore;
    private final KbDirectoryStore directoryStore;
    private final KbSeriesStore seriesStore;
    private final KbEsSyncStore esSyncStore;
    private final KbEsSyncSettings settings;

    public KbIndexStateTx(
            KbDocumentStore documentStore,
            KbChunkStore chunkStore,
            KbTagStore tagStore,
            KbFaqStore faqStore,
            KbTaskStore taskStore,
            KbMemberStore memberStore,
            KbConfigStore configStore,
            KbDirectoryStore directoryStore,
            KbSeriesStore seriesStore,
            KbEsSyncStore esSyncStore,
            KbEsSyncSettings settings) {
        this.documentStore = documentStore;
        this.chunkStore = chunkStore;
        this.tagStore = tagStore;
        this.faqStore = faqStore;
        this.taskStore = taskStore;
        this.memberStore = memberStore;
        this.configStore = configStore;
        this.directoryStore = directoryStore;
        this.seriesStore = seriesStore;
        this.esSyncStore = esSyncStore;
        this.settings = settings;
    }

    private void mark(long seriesId, long documentId, DesiredState state) {
        if (settings.writesEnabled()) {
            esSyncStore.markDirty(seriesId, documentId, state, Instant.now());
        }
    }

    @Transactional
    public void ingestSucceeded(
            long taskId,
            long documentId,
            long seriesId,
            Integer pageCount,
            long charCount,
            int chunkCount,
            long configVersionId,
            long contentVersion) {
        documentStore.updateResult(
                documentId, pageCount, charCount, chunkCount, configVersionId, contentVersion);
        documentStore.updateStatus(documentId, DocStatus.READY, null, null);
        taskStore.markSucceeded(taskId);
        mark(seriesId, documentId, DesiredState.UPSERT);
    }

    @Transactional
    public void ingestFailed(
            long taskId, long documentId, long seriesId, String errorCode, String message) {
        chunkStore.deleteByDocument(documentId);
        documentStore.updateStatus(documentId, DocStatus.FAILED, errorCode, message);
        taskStore.markFailed(taskId, errorCode, message, null);
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public void ingestCanceled(long taskId, long documentId, long seriesId) {
        chunkStore.deleteByDocument(documentId);
        documentStore.updateStatus(documentId, DocStatus.PENDING, null, "入库任务已取消");
        taskStore.markCanceled(taskId);
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public IngestTask queueIngest(IngestTask draft) {
        IngestTask created = taskStore.insert(draft);
        if (created.documentId() != null) {
            documentStore.updateStatus(created.documentId(), DocStatus.PENDING, null, null);
            chunkStore.updateStatusByDocument(created.documentId(), "INACTIVE");
            mark(created.seriesId(), created.documentId(), DesiredState.DELETE);
        }
        return created;
    }

    @Transactional
    public void cancelTask(long taskId, long seriesId, Long documentId, boolean queued) {
        taskStore.requestCancel(taskId);
        if (queued) {
            taskStore.markCanceled(taskId);
        }
        if (documentId != null) {
            mark(seriesId, documentId, DesiredState.DELETE);
        }
    }

    @Transactional
    public void failQueuedTask(
            long taskId, long seriesId, long documentId, String errorCode, String message) {
        taskStore.markFailed(taskId, errorCode, message, null);
        chunkStore.deleteByDocument(documentId);
        documentStore.updateStatus(documentId, DocStatus.FAILED, errorCode, message);
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public void recoverCancelAndCleanup(long taskId, long documentId, long seriesId) {
        taskStore.markCanceled(taskId);
        chunkStore.deleteByDocument(documentId);
        documentStore.updateStatus(documentId, DocStatus.PENDING, null, "入库任务已取消");
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public void recoverRequeue(long taskId, long documentId, long seriesId) {
        documentStore.updateStatus(documentId, DocStatus.PENDING, null, null);
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public IngestTask recoverRetry(
            long currentTaskId,
            long documentId,
            long seriesId,
            IngestTask nextDraft,
            String message) {
        taskStore.markFailed(currentTaskId, "SERVICE_RESTART", message, null);
        chunkStore.deleteByDocument(documentId);
        IngestTask next = taskStore.insert(nextDraft);
        documentStore.updateStatus(documentId, DocStatus.PENDING, null, null);
        mark(seriesId, documentId, DesiredState.DELETE);
        return next;
    }

    @Transactional
    public void recoverExhausted(
            long taskId, long documentId, long seriesId, String message, String errorCode) {
        taskStore.markFailed(taskId, "SERVICE_RESTART", "服务重启导致入库中断", null);
        chunkStore.deleteByDocument(documentId);
        documentStore.updateStatus(documentId, DocStatus.FAILED, errorCode, message);
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public void deleteDocumentState(long documentId, long seriesId, Long cancelTaskId) {
        if (cancelTaskId != null) {
            taskStore.requestCancel(cancelTaskId);
        }
        documentStore.softDelete(documentId);
        chunkStore.deleteByDocument(documentId);
        tagStore.deleteDocumentTags(documentId);
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public void disableDocument(long documentId, long seriesId) {
        chunkStore.updateStatusByDocument(documentId, "INACTIVE");
        documentStore.updateStatus(documentId, DocStatus.DISABLED, null, null);
        mark(seriesId, documentId, DesiredState.DELETE);
    }

    @Transactional
    public void enableDocument(long documentId, long seriesId) {
        chunkStore.updateStatusByDocument(documentId, "ACTIVE");
        documentStore.updateStatus(documentId, DocStatus.READY, null, null);
        mark(seriesId, documentId, DesiredState.UPSERT);
    }

    @Transactional
    public void deleteSeriesState(long seriesId) {
        List<Document> documents = documentStore.findBySeries(seriesId, null, null, null);
        for (Document document : documents) {
            documentStore.softDelete(document.id());
        }
        chunkStore.deleteBySeries(seriesId);
        tagStore.deleteSeriesTags(seriesId);
        faqStore.deleteSeriesFaqs(seriesId);
        taskStore.deleteBySeries(seriesId);
        memberStore.deleteBySeries(seriesId);
        configStore.deleteBySeries(seriesId);
        directoryStore.deleteBySeries(seriesId);
        esSyncStore.deleteBySeriesDocuments(seriesId);
        mark(seriesId, 0L, DesiredState.DELETE);
        seriesStore.softDelete(seriesId);
    }
}
