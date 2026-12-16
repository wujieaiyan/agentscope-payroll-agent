package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * kb_series 的语句边界。
 *
 * <p>行记录只承载原始列：枚举解析、默认值与空串兜底留在 {@code KbSeriesStore}，
 * Mapper 不理解 {@code Series}/{@code IndexStrategy} 这类领域类型。
 */
public interface KbSeriesMapper {

    record SeriesRow(
            long seriesId,
            String name,
            String description,
            long deptId,
            long authorId,
            String indexStrategy,
            String status,
            Long activeConfigVersionId,
            int docCount,
            int readyDocCount,
            int failedDocCount,
            long chunkCount,
            long rowVersion,
            Instant createdAt,
            Instant updatedAt,
            Instant deletedAt) {}

    /** 插入参数载体：record 不可变，自增主键 {@code seriesId} 回填到这里。 */
    final class SeriesInsert {

        private final String name;
        private final String description;
        private final long deptId;
        private final long authorId;
        private final String indexStrategy;
        private final String status;
        private final Long activeConfigVersionId;
        private final Instant createdAt;
        private final Instant updatedAt;
        private Long seriesId;

        public SeriesInsert(
                String name,
                String description,
                long deptId,
                long authorId,
                String indexStrategy,
                String status,
                Long activeConfigVersionId,
                Instant createdAt,
                Instant updatedAt) {
            this.name = name;
            this.description = description;
            this.deptId = deptId;
            this.authorId = authorId;
            this.indexStrategy = indexStrategy;
            this.status = status;
            this.activeConfigVersionId = activeConfigVersionId;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public String getName() {
            return name;
        }

        public String getDescription() {
            return description;
        }

        public long getDeptId() {
            return deptId;
        }

        public long getAuthorId() {
            return authorId;
        }

        public String getIndexStrategy() {
            return indexStrategy;
        }

        public String getStatus() {
            return status;
        }

        public Long getActiveConfigVersionId() {
            return activeConfigVersionId;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public Instant getUpdatedAt() {
            return updatedAt;
        }

        public Long getSeriesId() {
            return seriesId;
        }

        public void setSeriesId(Long seriesId) {
            this.seriesId = seriesId;
        }

        public long seriesId() {
            return seriesId == null ? 0L : seriesId;
        }
    }

    List<SeriesRow> findAll();

    SeriesRow findById(
            @Param("seriesId") long seriesId, @Param("includeDeleted") boolean includeDeleted);

    List<SeriesRow> findByIds(@Param("ids") Collection<Long> ids);

    int insert(SeriesInsert row);

    int update(
            @Param("seriesId") long seriesId,
            @Param("name") String name,
            @Param("description") String description,
            @Param("deptId") long deptId,
            @Param("indexStrategy") String indexStrategy,
            @Param("status") String status,
            @Param("activeConfigVersionId") Long activeConfigVersionId,
            @Param("updatedAt") Instant updatedAt,
            @Param("bumpVersion") boolean bumpVersion);

    int updateStatus(
            @Param("seriesId") long seriesId,
            @Param("status") String status,
            @Param("updatedAt") Instant updatedAt);

    int softDelete(
            @Param("seriesId") long seriesId,
            @Param("deletedAt") Instant deletedAt,
            @Param("updatedAt") Instant updatedAt);

    int updateCounters(
            @Param("seriesId") long seriesId,
            @Param("docCount") int docCount,
            @Param("readyDocCount") int readyDocCount,
            @Param("failedDocCount") int failedDocCount,
            @Param("chunkCount") long chunkCount,
            @Param("updatedAt") Instant updatedAt);
}
