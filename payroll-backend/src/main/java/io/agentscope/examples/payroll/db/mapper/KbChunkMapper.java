package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * kb_chunk 的语句边界。向量以 JSON 文本存放，便于与 ES 索引互为回退。
 *
 * <p>行记录只承载原始列（分块层级保持字符串），枚举解析与默认值（向量来源、状态、创建时间）
 * 都留在 {@code KbChunkStore}。检索候选用 {@code NULL AS vector}/{@code NULL AS content}
 * 补齐列，保证单一 resultMap 能映射部分列查询。
 */
public interface KbChunkMapper {

    record ChunkRow(
            long chunkId,
            long seriesId,
            long documentId,
            Long parentChunkId,
            String chunkLevel,
            int seq,
            String content,
            String contentHash,
            int tokenCount,
            Integer charStart,
            Integer charEnd,
            Integer pageNo,
            String bbox,
            String titlePath,
            String metadata,
            String vector,
            String vectorSource,
            String status,
            Instant createdAt) {}

    record ContentRow(long chunkId, String content) {}

    record DocumentChunkCountRow(long documentId, long count) {}

    record VectorRow(long chunkId, String vector) {}

    record VectorUpdate(long chunkId, String vector) {}

    /** 分块 INSERT 的自增主键回填载体（单条与批量共用）。 */
    class ChunkInsert {
        private final long seriesId;
        private final long documentId;
        private final Long parentChunkId;
        private final String chunkLevel;
        private final int seq;
        private final String content;
        private final String contentHash;
        private final int tokenCount;
        private final Integer charStart;
        private final Integer charEnd;
        private final Integer pageNo;
        private final String bbox;
        private final String titlePath;
        private final String metadata;
        private final String vector;
        private final String vectorSource;
        private final String status;
        private final Instant createdAt;
        private Long id;

        public ChunkInsert(
                long seriesId,
                long documentId,
                Long parentChunkId,
                String chunkLevel,
                int seq,
                String content,
                String contentHash,
                int tokenCount,
                Integer charStart,
                Integer charEnd,
                Integer pageNo,
                String bbox,
                String titlePath,
                String metadata,
                String vector,
                String vectorSource,
                String status,
                Instant createdAt) {
            this.seriesId = seriesId;
            this.documentId = documentId;
            this.parentChunkId = parentChunkId;
            this.chunkLevel = chunkLevel;
            this.seq = seq;
            this.content = content;
            this.contentHash = contentHash;
            this.tokenCount = tokenCount;
            this.charStart = charStart;
            this.charEnd = charEnd;
            this.pageNo = pageNo;
            this.bbox = bbox;
            this.titlePath = titlePath;
            this.metadata = metadata;
            this.vector = vector;
            this.vectorSource = vectorSource;
            this.status = status;
            this.createdAt = createdAt;
        }

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public long getDocumentId() {
            return documentId;
        }

        public Long getParentChunkId() {
            return parentChunkId;
        }

        public String getChunkLevel() {
            return chunkLevel;
        }

        public int getSeq() {
            return seq;
        }

        public String getContent() {
            return content;
        }

        public String getContentHash() {
            return contentHash;
        }

        public int getTokenCount() {
            return tokenCount;
        }

        public Integer getCharStart() {
            return charStart;
        }

        public Integer getCharEnd() {
            return charEnd;
        }

        public Integer getPageNo() {
            return pageNo;
        }

        public String getBbox() {
            return bbox;
        }

        public String getTitlePath() {
            return titlePath;
        }

        public String getMetadata() {
            return metadata;
        }

        public String getVector() {
            return vector;
        }

        public String getVectorSource() {
            return vectorSource;
        }

        public String getStatus() {
            return status;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }
    }

    List<ChunkRow> findByDocument(@Param("documentId") long documentId);

    List<ChunkRow> findActiveBySeries(@Param("seriesId") long seriesId);

    List<ChunkRow> findActiveMetaBySeries(
            @Param("seriesId") long seriesId, @Param("limit") int limit);

    List<ChunkRow> findActiveKeysBySeries(
            @Param("seriesId") long seriesId, @Param("limit") int limit);

    List<ContentRow> findContentByIds(@Param("ids") Collection<Long> ids);

    List<VectorRow> findVectorsByIds(@Param("ids") Collection<Long> ids);

    List<ChunkRow> findByIds(@Param("ids") Collection<Long> ids);

    ChunkRow findById(@Param("chunkId") long chunkId);

    List<ChunkRow> findChildren(@Param("parentChunkId") long parentChunkId);

    long countByDocument(@Param("documentId") long documentId);

    long countBySeries(@Param("seriesId") long seriesId);

    List<ChunkRow> findActiveIndexableByDocument(@Param("documentId") long documentId);

    long countActiveIndexableByDocument(@Param("documentId") long documentId);

    List<DocumentChunkCountRow> countActiveIndexableByDocumentForSeries(
            @Param("seriesId") long seriesId);

    int deleteByDocument(@Param("documentId") long documentId);

    int deleteBySeries(@Param("seriesId") long seriesId);

    int updateVectors(
            @Param("rows") List<VectorUpdate> rows, @Param("vectorSource") String vectorSource);

    int updateStatusByDocument(
            @Param("documentId") long documentId, @Param("status") String status);

    int insertBatch(List<ChunkInsert> chunks);

    int insert(ChunkInsert chunk);
}
