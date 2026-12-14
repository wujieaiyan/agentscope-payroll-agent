package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * kb_config_version 的语句边界。
 *
 * <p>配置 JSON 与索引策略枚举的解析留在 store：Mapper 只收发字符串与时间戳，
 * 不感知 {@code IndexStrategy}/{@code ConfigVersion} 这类领域对象。
 */
public interface KbConfigMapper {

    record ConfigVersionRow(
            long versionId,
            long seriesId,
            int versionNo,
            String indexStrategy,
            String parseConfig,
            String chunkConfig,
            String retrievalConfig,
            String changeNote,
            long createdBy,
            Instant createdAt) {}

    /** 配置版本 INSERT 的自增主键回填载体。 */
    final class ConfigInsert {

        private final long seriesId;
        private final int versionNo;
        private final String indexStrategy;
        private final String parseConfig;
        private final String chunkConfig;
        private final String retrievalConfig;
        private final String changeNote;
        private final long createdBy;
        private final Instant createdAt;
        private long versionId;

        public ConfigInsert(
                long seriesId,
                int versionNo,
                String indexStrategy,
                String parseConfig,
                String chunkConfig,
                String retrievalConfig,
                String changeNote,
                long createdBy,
                Instant createdAt) {
            this.seriesId = seriesId;
            this.versionNo = versionNo;
            this.indexStrategy = indexStrategy;
            this.parseConfig = parseConfig;
            this.chunkConfig = chunkConfig;
            this.retrievalConfig = retrievalConfig;
            this.changeNote = changeNote;
            this.createdBy = createdBy;
            this.createdAt = createdAt;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public int getVersionNo() {
            return versionNo;
        }

        public String getIndexStrategy() {
            return indexStrategy;
        }

        public String getParseConfig() {
            return parseConfig;
        }

        public String getChunkConfig() {
            return chunkConfig;
        }

        public String getRetrievalConfig() {
            return retrievalConfig;
        }

        public String getChangeNote() {
            return changeNote;
        }

        public long getCreatedBy() {
            return createdBy;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public long getVersionId() {
            return versionId;
        }

        public void setVersionId(long versionId) {
            this.versionId = versionId;
        }
    }

    void insert(ConfigInsert row);

    ConfigVersionRow findById(@Param("versionId") long versionId);

    ConfigVersionRow findByIdAndSeries(
            @Param("versionId") long versionId, @Param("seriesId") long seriesId);

    ConfigVersionRow findLatest(@Param("seriesId") long seriesId);

    List<ConfigVersionRow> findBySeries(@Param("seriesId") long seriesId);

    int deleteBySeries(@Param("seriesId") long seriesId);
}
