package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbSeriesMapper;
import io.agentscope.examples.payroll.db.mapper.KbSeriesMapper.SeriesInsert;
import io.agentscope.examples.payroll.db.mapper.KbSeriesMapper.SeriesRow;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.SeriesStatus;
import io.agentscope.examples.payroll.kb.KbModels.Series;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_series 的持久化；SQL 在 {@link KbSeriesMapper}，枚举解析与默认值留在这里。 */
@Repository
public class KbSeriesStore {

    private final KbSeriesMapper mapper;

    public KbSeriesStore(KbSeriesMapper mapper) {
        this.mapper = mapper;
    }

    public List<Series> findAll() {
        try {
            return mapper.findAll().stream().map(KbSeriesStore::toSeries).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库失败：" + e.getMessage(), e);
        }
    }

    public Optional<Series> findById(long id, boolean includeDeleted) {
        try {
            return Optional.ofNullable(mapper.findById(id, includeDeleted))
                    .map(KbSeriesStore::toSeries);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库失败：" + e.getMessage(), e);
        }
    }

    /** 批量读取未删除的库；多库检索一次往返完成权限过滤前的加载。 */
    public List<Series> findByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        try {
            return mapper.findByIds(ids).stream().map(KbSeriesStore::toSeries).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库失败：" + e.getMessage(), e);
        }
    }

    public Series insert(Series series) {
        Instant now = Instant.now();
        SeriesInsert insert =
                new SeriesInsert(
                        series.name(),
                        series.description() == null ? "" : series.description(),
                        series.deptId(),
                        series.authorId(),
                        series.indexStrategy().name(),
                        series.status().name(),
                        series.activeConfigVersionId(),
                        now,
                        now);
        try {
            mapper.insert(insert);
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建知识库失败：" + e.getMessage(), e);
        }
        return findById(insert.seriesId(), true).orElseThrow();
    }

    public void update(Series series, boolean bumpVersion) {
        try {
            mapper.update(
                    series.id(),
                    series.name(),
                    series.description() == null ? "" : series.description(),
                    series.deptId(),
                    series.indexStrategy().name(),
                    series.status().name(),
                    series.activeConfigVersionId(),
                    Instant.now(),
                    bumpVersion);
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新知识库失败：" + e.getMessage(), e);
        }
    }

    public void updateStatus(long id, SeriesStatus status) {
        try {
            mapper.updateStatus(id, status.name(), Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新知识库状态失败：" + e.getMessage(), e);
        }
    }

    public void softDelete(long id) {
        Instant now = Instant.now();
        try {
            mapper.softDelete(id, now, now);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除知识库失败：" + e.getMessage(), e);
        }
    }

    public void updateCounters(
            long id, int docCount, int readyCount, int failedCount, long chunkCount) {
        try {
            mapper.updateCounters(id, docCount, readyCount, failedCount, chunkCount, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("刷新知识库统计失败：" + e.getMessage(), e);
        }
    }

    private static Series toSeries(SeriesRow row) {
        return new Series(
                row.seriesId(),
                row.name(),
                row.description(),
                row.deptId(),
                row.authorId(),
                IndexStrategy.parse(row.indexStrategy(), IndexStrategy.HYBRID),
                SeriesStatus.parse(row.status(), SeriesStatus.ACTIVE),
                row.activeConfigVersionId(),
                row.docCount(),
                row.readyDocCount(),
                row.failedDocCount(),
                row.chunkCount(),
                row.rowVersion(),
                row.createdAt(),
                row.updatedAt(),
                row.deletedAt());
    }
}
