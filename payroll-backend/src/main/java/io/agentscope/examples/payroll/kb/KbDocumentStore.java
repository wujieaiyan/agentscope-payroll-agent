package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbDocumentMapper;
import io.agentscope.examples.payroll.db.mapper.KbDocumentMapper.DocumentInsert;
import io.agentscope.examples.payroll.db.mapper.KbDocumentMapper.DocumentRow;
import io.agentscope.examples.payroll.db.mapper.KbDocumentMapper.DocumentStatusCounts;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_document 的 Mapper 存储。 */
@Repository
public class KbDocumentStore {

    private final KbDocumentMapper mapper;

    public KbDocumentStore(KbDocumentMapper mapper) {
        this.mapper = mapper;
    }

    public Optional<Document> findById(long documentId, long seriesId) {
        try {
            return Optional.ofNullable(mapper.findByIdAndSeries(documentId, seriesId))
                    .map(KbDocumentStore::toDocument);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档失败：" + e.getMessage(), e);
        }
    }

    public Optional<Document> findById(long documentId) {
        try {
            return Optional.ofNullable(mapper.findById(documentId)).map(KbDocumentStore::toDocument);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档失败：" + e.getMessage(), e);
        }
    }

    public List<Document> findByIds(long seriesId, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        try {
            return mapper.findByIds(seriesId, ids).stream()
                    .map(KbDocumentStore::toDocument)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档失败：" + e.getMessage(), e);
        }
    }

    public List<Document> findBySeries(
            long seriesId, Long directoryId, DocStatus status, String keyword) {
        return findBySeries(seriesId, directoryId, status, keyword, null, null, Integer.MAX_VALUE);
    }

    /**
     * 游标分页：与 {@code ORDER BY updated_at DESC, document_id DESC} 同序，
     * 游标取上一页最后一条的 {@code (updated_at, document_id)}，避免翻页重复或漏项。
     */
    public List<Document> findBySeries(
            long seriesId,
            Long directoryId,
            DocStatus status,
            String keyword,
            Instant cursorUpdatedAt,
            Long cursorDocumentId,
            int limit) {
        String pattern =
                keyword == null || keyword.isBlank()
                        ? null
                        : "%" + keyword.trim().toLowerCase(Locale.ROOT) + "%";
        try {
            return mapper.findBySeries(
                            seriesId,
                            directoryId,
                            status == null ? null : status.name(),
                            pattern,
                            cursorUpdatedAt,
                            cursorDocumentId,
                            Math.max(1, limit))
                    .stream()
                    .map(KbDocumentStore::toDocument)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档失败：" + e.getMessage(), e);
        }
    }

    public List<Document> findReadyBySeries(long seriesId) {
        try {
            return mapper.findReadyBySeries(seriesId).stream()
                    .map(KbDocumentStore::toDocument)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档失败：" + e.getMessage(), e);
        }
    }

    public Optional<Document> findBySha(long seriesId, String sha256) {
        try {
            return Optional.ofNullable(mapper.findBySha(seriesId, sha256))
                    .map(KbDocumentStore::toDocument);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档失败：" + e.getMessage(), e);
        }
    }

    public List<Document> findByDirectory(long seriesId, long directoryId) {
        try {
            return mapper.findByDirectory(seriesId, directoryId).stream()
                    .map(KbDocumentStore::toDocument)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档失败：" + e.getMessage(), e);
        }
    }

    public Document insert(Document draft) {
        Instant now = Instant.now();
        DocumentInsert insert =
                new DocumentInsert(
                        draft.seriesId(),
                        draft.directoryId(),
                        draft.name(),
                        draft.ext(),
                        draft.mimeType(),
                        draft.sizeBytes(),
                        draft.sha256(),
                        draft.storageKey(),
                        draft.status().name(),
                        draft.configVersionId(),
                        draft.uploadedBy(),
                        now,
                        now);
        try {
            mapper.insert(insert);
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存文档失败：" + e.getMessage(), e);
        }
        return findById(insert.getDocumentId()).orElseThrow();
    }

    public void updateStatus(long documentId, DocStatus status, String errorCode, String errorMessage) {
        try {
            mapper.updateStatus(
                    documentId,
                    status.name(),
                    errorCode,
                    errorMessage == null ? null : truncate(errorMessage, 500),
                    Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新文档状态失败：" + e.getMessage(), e);
        }
    }

    public void updateResult(
            long documentId,
            Integer pageCount,
            Long charCount,
            int chunkCount,
            Long configVersionId,
            long newContentVersion) {
        try {
            mapper.updateResult(
                    documentId,
                    pageCount,
                    charCount,
                    chunkCount,
                    configVersionId,
                    Math.max(1, newContentVersion),
                    Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新文档解析结果失败：" + e.getMessage(), e);
        }
    }

    /** 全量替换时效字段；rowVersion 不匹配时返回 false，由调用方转 409。 */
    public boolean updateEffectivity(
            long documentId,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String versionLabel,
            long expectedRowVersion) {
        try {
            return mapper.updateEffectivity(
                            documentId,
                            effectiveFrom,
                            effectiveTo,
                            versionLabel,
                            Instant.now(),
                            expectedRowVersion)
                    == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新文档时效失败：" + e.getMessage(), e);
        }
    }

    public void updateName(long documentId, String name) {
        try {
            mapper.updateName(documentId, name, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("重命名文档失败：" + e.getMessage(), e);
        }
    }

    public void move(long documentId, long directoryId) {
        try {
            mapper.move(documentId, directoryId, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("移动文档失败：" + e.getMessage(), e);
        }
    }

    public void softDelete(long documentId) {
        Instant now = Instant.now();
        try {
            mapper.softDelete(documentId, now, now);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除文档失败：" + e.getMessage(), e);
        }
    }

    public int[] countStatus(long seriesId) {
        int[] counters = new int[3];
        try {
            DocumentStatusCounts counts = mapper.countStatus(seriesId);
            if (counts == null) {
                return counters;
            }
            counters[0] = counts.total();
            counters[1] = counts.ready();
            counters[2] = counts.failed();
            return counters;
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计文档失败：" + e.getMessage(), e);
        }
    }

    public long sumChunkCount(long seriesId) {
        try {
            return mapper.sumChunkCount(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计文档分块失败：" + e.getMessage(), e);
        }
    }

    public void clearStorageKey(long documentId) {
        try {
            mapper.clearStorageKey(documentId, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理文档存储引用失败：" + e.getMessage(), e);
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static Document toDocument(DocumentRow row) {
        return new Document(
                row.documentId(),
                row.seriesId(),
                row.directoryId(),
                row.name(),
                row.ext(),
                row.mimeType(),
                row.sizeBytes(),
                row.sha256(),
                row.storageKey(),
                row.pageCount(),
                row.charCount(),
                DocStatus.parse(row.status(), DocStatus.PENDING),
                row.errorCode(),
                row.errorMessage(),
                row.chunkCount(),
                row.configVersionId(),
                row.uploadedBy(),
                row.rowVersion(),
                row.createdAt(),
                row.updatedAt(),
                row.deletedAt(),
                row.effectiveFrom(),
                row.effectiveTo(),
                row.versionLabel(),
                row.contentVersion());
    }
}
