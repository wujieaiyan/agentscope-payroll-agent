package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbConfigMapper;
import io.agentscope.examples.payroll.db.mapper.KbConfigMapper.ConfigInsert;
import io.agentscope.examples.payroll.db.mapper.KbConfigMapper.ConfigVersionRow;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbModels.ConfigVersion;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_config_version 的存储；SQL 在 {@link KbConfigMapper}。 */
@Repository
public class KbConfigStore {

    private final KbConfigMapper mapper;

    public KbConfigStore(KbConfigMapper mapper) {
        this.mapper = mapper;
    }

    public ConfigVersion insert(
            long seriesId,
            int versionNo,
            IndexStrategy strategy,
            String parse,
            String chunk,
            String retrieval,
            String note,
            long createdBy) {
        ConfigInsert row =
                new ConfigInsert(
                        seriesId,
                        versionNo,
                        strategy.name(),
                        parse,
                        chunk,
                        retrieval,
                        note == null ? "" : note,
                        createdBy,
                        Instant.now());
        try {
            mapper.insert(row);
            return findById(row.getVersionId()).orElseThrow();
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存知识库配置失败：" + e.getMessage(), e);
        }
    }

    public Optional<ConfigVersion> findById(long id) {
        try {
            return Optional.ofNullable(mapper.findById(id)).map(KbConfigStore::toVersion);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库配置失败：" + e.getMessage(), e);
        }
    }

    public Optional<ConfigVersion> findByIdAndSeries(long id, long seriesId) {
        try {
            return Optional.ofNullable(mapper.findByIdAndSeries(id, seriesId))
                    .map(KbConfigStore::toVersion);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库配置失败：" + e.getMessage(), e);
        }
    }

    public Optional<ConfigVersion> findLatest(long seriesId) {
        try {
            return Optional.ofNullable(mapper.findLatest(seriesId)).map(KbConfigStore::toVersion);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库配置失败：" + e.getMessage(), e);
        }
    }

    public List<ConfigVersion> findBySeries(long seriesId) {
        try {
            return mapper.findBySeries(seriesId).stream().map(KbConfigStore::toVersion).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库配置失败：" + e.getMessage(), e);
        }
    }

    public void deleteBySeries(long seriesId) {
        try {
            mapper.deleteBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理知识库配置失败：" + e.getMessage(), e);
        }
    }

    private static ConfigVersion toVersion(ConfigVersionRow row) {
        return new ConfigVersion(
                row.versionId(),
                row.seriesId(),
                row.versionNo(),
                IndexStrategy.parse(row.indexStrategy(), IndexStrategy.HYBRID),
                row.parseConfig(),
                row.chunkConfig(),
                row.retrievalConfig(),
                row.changeNote(),
                row.createdBy(),
                row.createdAt());
    }
}
