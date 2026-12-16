package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbEsSyncMapper;
import io.agentscope.examples.payroll.db.mapper.KbEsSyncMapper.EsSyncRow;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.DesiredState;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.FailureType;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.SyncStatus;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_es_sync 的 MyBatis 存储；状态机 CAS 语义见规格 §5.4。 */
@Repository
public class KbEsSyncStore {

    private final KbEsSyncMapper mapper;

    public KbEsSyncStore(KbEsSyncMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 登记期望状态：无行插入 revision=1/PENDING；行处于未过期 PROCESSING 租约时保留租约只递增
     * revision 并清失败字段（在途 worker 的 CAS 会失败）；其余状态重置为 PENDING/attempts=0。
     */
    public Optional<KbEsSyncModels.EsSyncRow> markDirty(
            long seriesId, long documentId, DesiredState desiredState, Instant now) {
        Instant at = millis(now);
        try {
            int inserted = mapper.insertIgnore(seriesId, documentId, desiredState.name(), at);
            EsSyncRow row = mapper.findByTargetForUpdate(seriesId, documentId);
            if (row == null) {
                return Optional.empty();
            }
            if (inserted == 1) {
                return Optional.of(toRow(row));
            }
            boolean activeLease =
                    "PROCESSING".equals(row.syncStatus())
                            && row.leaseUntil() != null
                            && !row.leaseUntil().isBefore(at);
            if (activeLease) {
                mapper.updateMarkDirtyKeepLease(row.syncId(), desiredState.name(), at);
            } else {
                mapper.updateMarkDirtyReset(row.syncId(), desiredState.name(), at);
            }
            return Optional.ofNullable(mapper.findById(row.syncId())).map(KbEsSyncStore::toRow);
        } catch (DataAccessException e) {
            throw new IllegalStateException("登记 ES 同步任务失败：" + e.getMessage(), e);
        }
    }

    public Optional<KbEsSyncModels.EsSyncRow> findByTarget(long seriesId, long documentId) {
        try {
            return Optional.ofNullable(mapper.findByTarget(seriesId, documentId))
                    .map(KbEsSyncStore::toRow);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 ES 同步行失败：" + e.getMessage(), e);
        }
    }

    public Optional<KbEsSyncModels.EsSyncRow> findById(long syncId) {
        try {
            return Optional.ofNullable(mapper.findById(syncId)).map(KbEsSyncStore::toRow);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 ES 同步行失败：" + e.getMessage(), e);
        }
    }

    public List<KbEsSyncModels.EsSyncRow> findBySeries(long seriesId) {
        try {
            return mapper.findBySeries(seriesId).stream().map(KbEsSyncStore::toRow).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询系列 ES 同步行失败：" + e.getMessage(), e);
        }
    }

    public List<Long> findAllSeriesIdsWithRows() {
        try {
            return mapper.findAllSeriesIdsWithRows();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 ES 同步系列失败：" + e.getMessage(), e);
        }
    }

    public List<KbEsSyncModels.EsSyncRow> findDue(Instant now, int limit) {
        try {
            return mapper.findDue(millis(now), Math.max(1, limit)).stream()
                    .map(KbEsSyncStore::toRow)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询到期 ES 同步行失败：" + e.getMessage(), e);
        }
    }

    public boolean claim(
            long syncId,
            long revision,
            String token,
            Instant now,
            Instant leaseUntil,
            boolean ignoreRetryAt) {
        try {
            int affected =
                    ignoreRetryAt
                            ? mapper.claimNow(
                                    syncId, revision, token, millis(now), millis(leaseUntil))
                            : mapper.claim(syncId, revision, token, millis(now), millis(leaseUntil));
            return affected == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("认领 ES 同步行失败：" + e.getMessage(), e);
        }
    }

    public boolean renewLease(long syncId, String token, Instant leaseUntil, Instant now) {
        try {
            return mapper.renewLease(syncId, token, millis(leaseUntil), millis(now)) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("续期 ES 同步租约失败：" + e.getMessage(), e);
        }
    }

    public boolean markSynced(
            long syncId, long revision, String token, String indexUuid, Instant now) {
        try {
            return mapper.markSynced(syncId, revision, token, indexUuid, millis(now)) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("标记 ES 同步成功失败：" + e.getMessage(), e);
        }
    }

    public boolean markFailed(
            long syncId,
            long revision,
            String token,
            FailureType failureType,
            int attempts,
            String errorCode,
            String error,
            Instant nextRetryAt,
            Instant now) {
        try {
            return mapper.markFailed(
                            syncId,
                            revision,
                            token,
                            failureType == null ? null : failureType.name(),
                            attempts,
                            errorCode,
                            error,
                            millis(nextRetryAt),
                            millis(now))
                    == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("标记 ES 同步失败状态失败：" + e.getMessage(), e);
        }
    }

    public boolean releaseLeasePending(
            long syncId,
            long revision,
            String token,
            int attempts,
            FailureType failureType,
            String errorCode,
            String error,
            Instant nextRetryAt,
            Instant now) {
        try {
            return mapper.releaseLeasePending(
                            syncId,
                            revision,
                            token,
                            attempts,
                            failureType == null ? null : failureType.name(),
                            errorCode,
                            error,
                            millis(nextRetryAt),
                            millis(now))
                    == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("释放 ES 同步租约失败：" + e.getMessage(), e);
        }
    }

    public boolean deleteClaimed(long syncId, long revision, String token) {
        try {
            return mapper.deleteClaimed(syncId, revision, token) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除 ES 同步行失败：" + e.getMessage(), e);
        }
    }

    public boolean hasUnsynced(long seriesId) {
        try {
            return mapper.countUnsynced(seriesId) > 0;
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 ES 同步未完成状态失败：" + e.getMessage(), e);
        }
    }

    public List<KbEsSyncMapper.StatusCountRow> countStatus(Long seriesId) {
        try {
            return mapper.countStatus(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计 ES 同步状态失败：" + e.getMessage(), e);
        }
    }

    public List<KbEsSyncMapper.FailedSeriesRow> failedSeriesTop(int limit) {
        try {
            return mapper.failedSeriesTop(Math.max(1, limit));
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计 ES 同步失败系列失败：" + e.getMessage(), e);
        }
    }

    public KbEsSyncMapper.SeriesSyncStatsRow seriesSyncStats(long seriesId) {
        try {
            KbEsSyncMapper.SeriesSyncStatsRow row = mapper.seriesSyncStats(seriesId);
            return row == null
                    ? new KbEsSyncMapper.SeriesSyncStatsRow(null, null, null)
                    : row;
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询系列 ES 同步时间统计失败：" + e.getMessage(), e);
        }
    }

    public List<KbEsSyncMapper.FailureSampleRow> failureSamples(Long seriesId, int limit) {
        try {
            return mapper.failureSamples(seriesId, Math.max(1, limit));
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 ES 同步失败样例失败：" + e.getMessage(), e);
        }
    }

    public int requeueFailedBySeries(long seriesId, Instant now) {
        try {
            return mapper.requeueFailedBySeries(seriesId, millis(now));
        } catch (DataAccessException e) {
            throw new IllegalStateException("重置系列 ES 同步失败项失败：" + e.getMessage(), e);
        }
    }

    public int requeueTransientFailedBefore(Long seriesId, Instant cutoff, Instant now) {
        try {
            return mapper.requeueTransientFailedBefore(seriesId, millis(cutoff), millis(now));
        } catch (DataAccessException e) {
            throw new IllegalStateException("重置 ES 同步瞬时失败项失败：" + e.getMessage(), e);
        }
    }

    public int deleteSyncedBefore(Instant cutoff) {
        try {
            return mapper.deleteSyncedBefore(millis(cutoff));
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理 ES 同步历史行失败：" + e.getMessage(), e);
        }
    }

    public int deleteBySeriesDocuments(long seriesId) {
        try {
            return mapper.deleteBySeriesDocuments(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理系列文档级 ES 同步行失败：" + e.getMessage(), e);
        }
    }

    /** 列精度为 TIMESTAMP(3)，统一向下截断到毫秒，避免 MySQL 四舍五入把到期时间推到查询时刻之后。 */
    private static Instant millis(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
    }

    private static KbEsSyncModels.EsSyncRow toRow(EsSyncRow row) {
        return new KbEsSyncModels.EsSyncRow(
                row.syncId(),
                row.seriesId(),
                row.documentId(),
                DesiredState.parse(row.desiredState(), DesiredState.DELETE),
                row.revision(),
                row.syncedRevision(),
                SyncStatus.parse(row.syncStatus(), SyncStatus.PENDING),
                row.attempts(),
                row.nextRetryAt(),
                row.leaseUntil(),
                row.leaseToken(),
                FailureType.parse(row.failureType()),
                row.lastErrorCode(),
                row.lastError(),
                row.indexUuid(),
                row.lastSyncedAt(),
                row.createdAt(),
                row.updatedAt());
    }
}
