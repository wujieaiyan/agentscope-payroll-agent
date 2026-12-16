package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code kb_document} 的语句边界。
 *
 * <p>状态枚举、错误信息截断、{@code content_version} 下限与乐观锁影响行数判断留在
 * {@code KbDocumentStore}；Mapper 只收发原始列与标量过滤条件。
 */
public interface KbDocumentMapper {

    record DocumentRow(
            long documentId,
            long seriesId,
            long directoryId,
            String name,
            String ext,
            String mimeType,
            long sizeBytes,
            String sha256,
            String storageKey,
            Integer pageCount,
            Long charCount,
            String status,
            String errorCode,
            String errorMessage,
            int chunkCount,
            Long configVersionId,
            long uploadedBy,
            long rowVersion,
            Instant createdAt,
            Instant updatedAt,
            Instant deletedAt,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String versionLabel,
            long contentVersion) {}

    /** 状态聚合：{@code ready}/{@code failed} 由 SUM(CASE...) 得出，空库时两列为 0。 */
    record DocumentStatusCounts(int total, int ready, int failed) {}

    /** 插入参数载体：自增主键 {@code documentId} 回填到这里。 */
    final class DocumentInsert {

        private final long seriesId;
        private final long directoryId;
        private final String name;
        private final String ext;
        private final String mimeType;
        private final long sizeBytes;
        private final String sha256;
        private final String storageKey;
        private final String status;
        private final Long configVersionId;
        private final long uploadedBy;
        private final Instant createdAt;
        private final Instant updatedAt;
        private long documentId;

        public DocumentInsert(
                long seriesId,
                long directoryId,
                String name,
                String ext,
                String mimeType,
                long sizeBytes,
                String sha256,
                String storageKey,
                String status,
                Long configVersionId,
                long uploadedBy,
                Instant createdAt,
                Instant updatedAt) {
            this.seriesId = seriesId;
            this.directoryId = directoryId;
            this.name = name;
            this.ext = ext;
            this.mimeType = mimeType;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
            this.storageKey = storageKey;
            this.status = status;
            this.configVersionId = configVersionId;
            this.uploadedBy = uploadedBy;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public long getDirectoryId() {
            return directoryId;
        }

        public String getName() {
            return name;
        }

        public String getExt() {
            return ext;
        }

        public String getMimeType() {
            return mimeType;
        }

        public long getSizeBytes() {
            return sizeBytes;
        }

        public String getSha256() {
            return sha256;
        }

        public String getStorageKey() {
            return storageKey;
        }

        public String getStatus() {
            return status;
        }

        public Long getConfigVersionId() {
            return configVersionId;
        }

        public long getUploadedBy() {
            return uploadedBy;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public Instant getUpdatedAt() {
            return updatedAt;
        }

        public long getDocumentId() {
            return documentId;
        }

        public void setDocumentId(long documentId) {
            this.documentId = documentId;
        }
    }

    DocumentRow findByIdAndSeries(
            @Param("documentId") long documentId, @Param("seriesId") long seriesId);

    DocumentRow findById(@Param("documentId") long documentId);

    List<DocumentRow> findByIds(
            @Param("seriesId") long seriesId, @Param("ids") Collection<Long> ids);

    /**
     * 游标分页：{@code namePattern} 为 null 时不做名称过滤，游标两列同时非空才追加翻页条件。
     */
    List<DocumentRow> findBySeries(
            @Param("seriesId") long seriesId,
            @Param("directoryId") Long directoryId,
            @Param("status") String status,
            @Param("namePattern") String namePattern,
            @Param("cursorUpdatedAt") Instant cursorUpdatedAt,
            @Param("cursorDocumentId") Long cursorDocumentId,
            @Param("limit") int limit);

    List<DocumentRow> findReadyBySeries(@Param("seriesId") long seriesId);

    DocumentRow findBySha(@Param("seriesId") long seriesId, @Param("sha256") String sha256);

    List<DocumentRow> findByDirectory(
            @Param("seriesId") long seriesId, @Param("directoryId") long directoryId);

    void insert(DocumentInsert row);

    int updateStatus(
            @Param("documentId") long documentId,
            @Param("status") String status,
            @Param("errorCode") String errorCode,
            @Param("errorMessage") String errorMessage,
            @Param("updatedAt") Instant updatedAt);

    int updateResult(
            @Param("documentId") long documentId,
            @Param("pageCount") Integer pageCount,
            @Param("charCount") Long charCount,
            @Param("chunkCount") int chunkCount,
            @Param("configVersionId") Long configVersionId,
            @Param("contentVersion") long contentVersion,
            @Param("updatedAt") Instant updatedAt);

    /** 全量替换时效字段；{@code row_version} 不匹配时影响行数为 0，由 store 转布尔。 */
    int updateEffectivity(
            @Param("documentId") long documentId,
            @Param("effectiveFrom") LocalDate effectiveFrom,
            @Param("effectiveTo") LocalDate effectiveTo,
            @Param("versionLabel") String versionLabel,
            @Param("updatedAt") Instant updatedAt,
            @Param("expectedRowVersion") long expectedRowVersion);

    int updateName(
            @Param("documentId") long documentId,
            @Param("name") String name,
            @Param("updatedAt") Instant updatedAt);

    int move(
            @Param("documentId") long documentId,
            @Param("directoryId") long directoryId,
            @Param("updatedAt") Instant updatedAt);

    int softDelete(
            @Param("documentId") long documentId,
            @Param("deletedAt") Instant deletedAt,
            @Param("updatedAt") Instant updatedAt);

    DocumentStatusCounts countStatus(@Param("seriesId") long seriesId);

    long sumChunkCount(@Param("seriesId") long seriesId);

    int clearStorageKey(
            @Param("documentId") long documentId, @Param("updatedAt") Instant updatedAt);
}
