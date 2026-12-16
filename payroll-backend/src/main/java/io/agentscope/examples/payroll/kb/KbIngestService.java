package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.kb.KbChunkingService.Draft;
import io.agentscope.examples.payroll.kb.KbConfigModels.ConfigPayload;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEnums.TaskStatus;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.kb.KbModels.ConfigVersion;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.agentscope.examples.payroll.kb.KbModels.IngestTask;
import io.agentscope.examples.payroll.kb.parse.KbAbortSignal;
import io.agentscope.examples.payroll.kb.parse.KbParseCanceled;
import io.agentscope.examples.payroll.kb.parse.KbParseRequest;
import io.agentscope.examples.payroll.kb.parse.KbParsedDocument;
import io.agentscope.examples.payroll.kb.parse.KbParserPort;
import io.agentscope.payroll.parser.ocr.OcrCanceled;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 入库流水线：解析 → 分块 → 嵌入 → 写 H2 与 ES，支持取消与失败落库。 */
@Service
public class KbIngestService {

    private static final Logger log = LoggerFactory.getLogger(KbIngestService.class);
    /** 嵌入服务单次请求上限；向量回写与行插入各自按 100/批。 */
    private static final int EMBED_BATCH = 16;
    private static final int WRITE_BATCH = 100;

    private final KbTaskStore taskStore;
    private final KbDocumentStore documentStore;
    private final KbChunkStore chunkStore;
    private final KbSeriesService seriesService;
    private final KbConfigService configService;
    private final KbParserPort parserService;
    private final KbChunkingService chunkingService;
    private final KbEmbeddingService embeddingService;
    private final KbStorageService storageService;
    private final KbIndexStateTx indexStateTx;
    private final KbEsSyncService syncService;
    private final KbEsSyncSettings syncSettings;

    public KbIngestService(
            KbTaskStore taskStore,
            KbDocumentStore documentStore,
            KbChunkStore chunkStore,
            KbSeriesService seriesService,
            KbConfigService configService,
            KbParserPort parserService,
            KbChunkingService chunkingService,
            KbEmbeddingService embeddingService,
            KbStorageService storageService,
            KbIndexStateTx indexStateTx,
            KbEsSyncService syncService,
            KbEsSyncSettings syncSettings) {
        this.taskStore = taskStore;
        this.documentStore = documentStore;
        this.chunkStore = chunkStore;
        this.seriesService = seriesService;
        this.configService = configService;
        this.parserService = parserService;
        this.chunkingService = chunkingService;
        this.embeddingService = embeddingService;
        this.storageService = storageService;
        this.indexStateTx = indexStateTx;
        this.syncService = syncService;
        this.syncSettings = syncSettings;
    }

    public void run(long taskId) {
        IngestTask task = taskStore.findById(taskId).orElse(null);
        if (task == null || task.status() != TaskStatus.QUEUED) {
            return;
        }
        if (taskStore.markRunning(taskId, "PREPARE", 2) == 0) {
            return;
        }
        long started = System.currentTimeMillis();
        Document document =
                task.documentId() == null
                        ? null
                        : documentStore.findById(task.documentId()).orElse(null);
        if (document == null || document.deletedAt() != null) {
            fail(taskId, null, "DOCUMENT_MISSING", "文档不存在或已删除", started);
            return;
        }
        try {
            log(taskId, "PREPARE", "开始入库：" + document.name(), null);
            ensureNotCanceled(taskId);
            documentStore.updateStatus(document.id(), DocStatus.PARSING, null, null);
            Path file = storageService.resolve(document.storageKey());
            if (!storageService.exists(document.storageKey())) {
                throw new PayrollException("源文件不存在，请重新上传文档");
            }
            ConfigVersion config = configService.requireConfig(document.seriesId(), task.configVersionId());
            if (config == null) {
                throw new PayrollException("知识库尚未配置解析规则");
            }
            ConfigPayload payload = configService.payload(config);

            long stage = System.currentTimeMillis();
            KbParsedDocument parsed =
                    parserService.parse(
                            new KbParseRequest(
                                    document.id(),
                                    file,
                                    document.storageKey(),
                                    document.ext(),
                                    document.mimeType(),
                                    payload.parse),
                            (pageNo, totalPages, ocrPages) -> {
                                ensureNotCanceled(taskId);
                                if (pageNo % 20 != 0 && pageNo != totalPages) {
                                    return;
                                }
                                int progress =
                                        2
                                                + (int)
                                                        Math.floor(
                                                                28.0 * pageNo
                                                                        / Math.max(1, totalPages));
                                taskStore.updateProgress(
                                        taskId, "PARSE", Math.max(2, Math.min(30, progress)));
                                log(
                                        taskId,
                                        "PARSE",
                                        "扫描页 OCR 进度："
                                                + pageNo
                                                + "/"
                                                + totalPages
                                                + "，已识别 "
                                                + ocrPages
                                                + " 页",
                                        null);
                            },
                            () -> taskStore.cancelRequested(taskId));
            if (parsed.text() == null || parsed.text().strip().length() < 10) {
                throw new PayrollException("解析文本过短或为空，请确认文档包含可提取文字");
            }
            log(
                    taskId,
                    "PARSE",
                    "解析完成：页数="
                            + parsed.pageCount()
                            + "，字符数="
                            + parsed.text().length(),
                    (int) (System.currentTimeMillis() - stage));
            taskStore.updateProgress(taskId, "PARSE", 30);
            ensureNotCanceled(taskId);

            documentStore.updateStatus(document.id(), DocStatus.CHUNKING, null, null);
            stage = System.currentTimeMillis();
            List<Draft> drafts = chunkingService.chunk(parsed, document.name(), payload.chunk);
            if (drafts.isEmpty()) {
                throw new PayrollException("分块结果为空，请调整分块配置后重试");
            }
            log(
                    taskId,
                    "CHUNK",
                    "分块完成：" + drafts.size() + " 块（策略 " + payload.chunk.strategy + "）",
                    (int) (System.currentTimeMillis() - stage));
            taskStore.updateProgress(taskId, "CHUNK", 45);
            ensureNotCanceled(taskId);

            documentStore.updateStatus(document.id(), DocStatus.INDEXING, null, null);
            chunkStore.deleteByDocument(document.id());

            List<Long> chunkIds = persistDrafts(document, drafts);
            ensureNotCanceled(taskId);
            embedChunks(taskId, chunkIds, drafts);

            List<Chunk> persisted = chunkStore.findByDocument(document.id());
            List<Chunk> indexed = new ArrayList<>();
            for (Chunk chunk : persisted) {
                if (chunk.level() != ChunkLevel.PARENT) {
                    indexed.add(chunk);
                }
            }
            stage = System.currentTimeMillis();
            long contentVersion =
                    document.contentVersion() + (document.chunkCount() > 0 ? 1 : 0);
            indexStateTx.ingestSucceeded(
                    taskId,
                    document.id(),
                    document.seriesId(),
                    parsed.pageCount() > 0 ? parsed.pageCount() : null,
                    (long) parsed.text().length(),
                    indexed.size(),
                    config.id(),
                    contentVersion);
            seriesService.refreshCounters(document.seriesId());
            KbEsSyncService.SyncOutcome outcome =
                    syncService.syncNow(document.seriesId(), document.id());
            if (syncSettings.writesEnabled()
                    && !syncSettings.asyncIngestEnabled()
                    && outcome != KbEsSyncService.SyncOutcome.SYNCED) {
                throw new PayrollException("ES 索引同步失败，请恢复后重试（状态=" + outcome + "）");
            }
            if (!syncSettings.writesEnabled()) {
                log(
                        taskId,
                        "INDEX",
                        "ES 未启用或补偿关闭，仅保留本地索引",
                        (int) (System.currentTimeMillis() - stage));
            } else if (outcome == KbEsSyncService.SyncOutcome.SYNCED) {
                log(
                        taskId,
                        "INDEX",
                        "ES 索引完成：" + indexed.size() + " 块",
                        (int) (System.currentTimeMillis() - stage));
            } else {
                log(
                        taskId,
                        "INDEX",
                        "ES 索引同步未完成（" + outcome + "），由补偿任务继续",
                        (int) (System.currentTimeMillis() - stage));
            }
            log(
                    taskId,
                    "DONE",
                    "入库成功：" + indexed.size() + " 个检索块",
                    (int) (System.currentTimeMillis() - started));
        } catch (IngestCanceled | KbParseCanceled | OcrCanceled canceled) {
            if (document != null) {
                indexStateTx.ingestCanceled(taskId, document.id(), document.seriesId());
                seriesService.refreshCounters(document.seriesId());
                syncService.syncNow(document.seriesId(), document.id());
            } else {
                taskStore.markCanceled(taskId);
            }
            log(taskId, "CANCEL", "任务已取消并清理临时分块", null);
        } catch (Exception e) {
            log.error(
                    "[知识库] 入库失败：task={}，document={}",
                    taskId,
                    document == null ? null : document.id(),
                    e);
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (document != null) {
                taskStore.appendLog(taskId, "FAILED", "ERROR", message, null);
                indexStateTx.ingestFailed(
                        taskId, document.id(), document.seriesId(), "INGEST_FAILED", message);
                seriesService.refreshCounters(document.seriesId());
                syncService.syncNow(document.seriesId(), document.id());
            } else {
                taskStore.markFailed(taskId, "INGEST_FAILED", message, null);
            }
        }
    }

    private List<Long> persistDrafts(Document document, List<Draft> drafts) {
        Long[] ids = new Long[drafts.size()];
        List<Integer> parents = new ArrayList<>();
        List<Integer> children = new ArrayList<>();
        for (int i = 0; i < drafts.size(); i++) {
            if (drafts.get(i).level() == ChunkLevel.PARENT) {
                parents.add(i);
            } else {
                children.add(i);
            }
        }
        // 父块先入库拿到主键，子块的 parent_chunk_id 才能在同一批里正确引用。
        insertDrafts(document, drafts, parents, ids);
        insertDrafts(document, drafts, children, ids);
        List<Long> ordered = new ArrayList<>(drafts.size());
        for (Long id : ids) {
            ordered.add(id);
        }
        return ordered;
    }

    private void insertDrafts(
            Document document, List<Draft> drafts, List<Integer> indexes, Long[] ids) {
        for (int start = 0; start < indexes.size(); start += WRITE_BATCH) {
            int end = Math.min(start + WRITE_BATCH, indexes.size());
            List<Chunk> batch = new ArrayList<>(end - start);
            for (int k = start; k < end; k++) {
                Draft draft = drafts.get(indexes.get(k));
                Long parentChunkId =
                        draft.parentIndex() == null ? null : ids[draft.parentIndex()];
                if (draft.parentIndex() != null && parentChunkId == null) {
                    throw new IllegalStateException(
                            "父分块缺少主键，分块序号=" + draft.parentIndex());
                }
                batch.add(toChunk(document, draft, parentChunkId));
            }
            List<Long> inserted = chunkStore.insertBatchReturningIds(batch);
            for (int k = 0; k < inserted.size(); k++) {
                ids[indexes.get(start + k)] = inserted.get(k);
            }
        }
    }

    private static Chunk toChunk(Document document, Draft draft, Long parentChunkId) {
        return new Chunk(
                0L,
                document.seriesId(),
                document.id(),
                parentChunkId,
                draft.level(),
                draft.seq(),
                draft.content(),
                draft.contentHash(),
                draft.tokenCount(),
                draft.charStart(),
                draft.charEnd(),
                draft.pageNo(),
                null,
                draft.titlePath(),
                draft.metadata(),
                null,
                null,
                "ACTIVE",
                Instant.now());
    }

    private void embedChunks(long taskId, List<Long> ids, List<Draft> drafts) {
        int embedded = 0;
        String source = "OLLAMA";
        List<Long> pendingIds = new ArrayList<>(WRITE_BATCH);
        List<String> pendingVectors = new ArrayList<>(WRITE_BATCH);
        for (int start = 0; start < drafts.size(); start += EMBED_BATCH) {
            ensureNotCanceled(taskId);
            int end = Math.min(start + EMBED_BATCH, drafts.size());
            List<String> texts = new ArrayList<>();
            List<Long> targets = new ArrayList<>();
            for (int i = start; i < end; i++) {
                if (drafts.get(i).level() == ChunkLevel.PARENT) {
                    continue;
                }
                texts.add(drafts.get(i).content());
                targets.add(ids.get(i));
            }
            if (texts.isEmpty()) {
                continue;
            }
            // 入库不做哈希降级：嵌入失败让任务 FAILED 后重试，避免把 HASH 向量当语义向量。
            KbEmbeddingService.Embedding embedding = embeddingService.embedStrict(texts);
            source = embedding.source();
            for (int i = 0; i < targets.size(); i++) {
                pendingIds.add(targets.get(i));
                pendingVectors.add(embeddingService.toJson(embedding.vectors().get(i)));
                if (pendingIds.size() >= WRITE_BATCH) {
                    chunkStore.updateVectorsBatch(pendingIds, pendingVectors, source);
                    pendingIds.clear();
                    pendingVectors.clear();
                }
            }
            embedded += targets.size();
            taskStore.updateProgress(
                    taskId, "EMBED", 45 + Math.min(45, (int) (45.0 * end / drafts.size())));
        }
        if (!pendingIds.isEmpty()) {
            chunkStore.updateVectorsBatch(pendingIds, pendingVectors, source);
        }
        taskStore.appendLog(taskId, "EMBED", "INFO", "嵌入完成：" + embedded + " 块，来源 " + source, null);
    }

    /** 清理未完成入库留下的分块；启动恢复兼容入口（索引意图由事务边界登记）。 */
    public void cleanupArtifacts(long documentId) {
        try {
            chunkStore.deleteByDocument(documentId);
        } catch (RuntimeException e) {
            log.warn("[知识库] 清理分块失败：{}", e.getMessage());
        }
    }

    private void ensureNotCanceled(long taskId) {
        if (taskStore.cancelRequested(taskId)) {
            throw new IngestCanceled();
        }
    }

    private void fail(long taskId, Document document, String code, String message, long started) {
        if (document != null) {
            indexStateTx.ingestFailed(taskId, document.id(), document.seriesId(), code, message);
            seriesService.refreshCounters(document.seriesId());
            syncService.syncNow(document.seriesId(), document.id());
        } else {
            taskStore.markFailed(taskId, code, message, null);
        }
        log(taskId, "FAILED", message, (int) (System.currentTimeMillis() - started));
    }

    private void log(long taskId, String stage, String message, Integer costMs) {
        taskStore.appendLog(taskId, stage, "INFO", message, costMs);
    }

    private static final class IngestCanceled extends RuntimeException
            implements KbAbortSignal {
        private IngestCanceled() {
            super(null, null, false, false);
        }
    }
}
