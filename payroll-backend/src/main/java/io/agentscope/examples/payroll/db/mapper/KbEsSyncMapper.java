package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * kb_es_sync 的语句边界。行记录只承载原始列；枚举解析、时间与默认值留在 {@code KbEsSyncStore}。
 *
 * <p>状态机变更语句（claim/markSynced/markFailed/releaseLeasePending/deleteClaimed）都带
 * {@code revision} 与 {@code lease_token} 的 CAS 条件，避免过期执行覆盖新状态。
 */
public interface KbEsSyncMapper {

    record EsSyncRow(
            long syncId,
            long seriesId,
            long documentId,
            String desiredState,
            long revision,
            Long syncedRevision,
            String syncStatus,
            int attempts,
            Instant nextRetryAt,
            Instant leaseUntil,
            String leaseToken,
            String failureType,
            String lastErrorCode,
            String lastError,
            String indexUuid,
            Instant lastSyncedAt,
            Instant createdAt,
            Instant updatedAt) {}

    record StatusCountRow(String syncStatus, String failureType, long count) {}

    record FailedSeriesRow(
            long seriesId, long permanentCount, long transientCount, long failedCount) {}

    record FailureSampleRow(
            long seriesId, long documentId, String failureType, String lastErrorCode, String lastError) {}

    record SeriesSyncStatsRow(Instant lastSyncedAt, Instant lastUpdatedAt, Instant nextDueAt) {}

    int insertIgnore(
            @Param("seriesId") long seriesId,
            @Param("documentId") long documentId,
            @Param("desiredState") String desiredState,
            @Param("now") Instant now);

    EsSyncRow findByTargetForUpdate(
            @Param("seriesId") long seriesId, @Param("documentId") long documentId);

    EsSyncRow findByTarget(@Param("seriesId") long seriesId, @Param("documentId") long documentId);

    EsSyncRow findById(@Param("syncId") long syncId);

    List<EsSyncRow> findBySeries(@Param("seriesId") long seriesId);

    List<Long> findAllSeriesIdsWithRows();

    List<EsSyncRow> findDue(@Param("now") Instant now, @Param("limit") int limit);

    int updateMarkDirtyKeepLease(
            @Param("syncId") long syncId,
            @Param("desiredState") String desiredState,
            @Param("now") Instant now);

    int updateMarkDirtyReset(
            @Param("syncId") long syncId,
            @Param("desiredState") String desiredState,
            @Param("now") Instant now);

    int claim(
            @Param("syncId") long syncId,
            @Param("revision") long revision,
            @Param("token") String token,
            @Param("now") Instant now,
            @Param("leaseUntil") Instant leaseUntil);

    int claimNow(
            @Param("syncId") long syncId,
            @Param("revision") long revision,
            @Param("token") String token,
            @Param("now") Instant now,
            @Param("leaseUntil") Instant leaseUntil);

    int renewLease(
            @Param("syncId") long syncId,
            @Param("token") String token,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now);

    int markSynced(
            @Param("syncId") long syncId,
            @Param("revision") long revision,
            @Param("token") String token,
            @Param("indexUuid") String indexUuid,
            @Param("now") Instant now);

    int markFailed(
            @Param("syncId") long syncId,
            @Param("revision") long revision,
            @Param("token") String token,
            @Param("failureType") String failureType,
            @Param("attempts") int attempts,
            @Param("errorCode") String errorCode,
            @Param("error") String error,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("now") Instant now);

    int releaseLeasePending(
            @Param("syncId") long syncId,
            @Param("revision") long revision,
            @Param("token") String token,
            @Param("attempts") int attempts,
            @Param("failureType") String failureType,
            @Param("errorCode") String errorCode,
            @Param("error") String error,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("now") Instant now);

    int deleteClaimed(
            @Param("syncId") long syncId,
            @Param("revision") long revision,
            @Param("token") String token);

    long countUnsynced(@Param("seriesId") long seriesId);

    List<StatusCountRow> countStatus(@Param("seriesId") Long seriesId);

    List<FailedSeriesRow> failedSeriesTop(@Param("limit") int limit);

    SeriesSyncStatsRow seriesSyncStats(@Param("seriesId") long seriesId);

    List<FailureSampleRow> failureSamples(
            @Param("seriesId") Long seriesId, @Param("limit") int limit);

    int requeueFailedBySeries(@Param("seriesId") long seriesId, @Param("now") Instant now);

    int requeueTransientFailedBefore(
            @Param("seriesId") Long seriesId,
            @Param("cutoff") Instant cutoff,
            @Param("now") Instant now);

    int deleteSyncedBefore(@Param("cutoff") Instant cutoff);

    int deleteBySeriesDocuments(@Param("seriesId") long seriesId);
}
