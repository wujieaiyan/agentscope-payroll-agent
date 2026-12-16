package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 保留任务的批删与统计查询。表名与时间列由 {@link #selectExpiredIds} / {@link #deleteByIds}
 * 的 {@code table} 参数选择固定分支，SQL 与列名不来自外部输入。
 *
 * <p>「先取主键、再按主键删除」两步法保留：MySQL 8 不支持
 * {@code DELETE ... WHERE pk IN (SELECT ... LIMIT ?)}。
 */
public interface RetentionMapper {

    record AttachmentRow(long id, String storageKey) {}

    record TableStatRow(long rows, LocalDateTime earliest, LocalDateTime latest) {}

    record AttachmentStatRow(long rows, long bytes) {}

    List<Long> selectExpiredIds(
            @Param("table") String table,
            @Param("cutoff") LocalDateTime cutoff,
            @Param("limit") int limit);

    int deleteByIds(@Param("table") String table, @Param("ids") List<Long> ids);

    List<String> selectExpiredProposalIds(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    int deleteProposals(@Param("ids") List<String> ids);

    int expirePendingProposals(
            @Param("cutoff") LocalDateTime cutoff, @Param("now") LocalDateTime now);

    List<String> selectOrphanProposalIds(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    List<AttachmentRow> selectExpiredAttachments(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    List<AttachmentRow> selectOrphanAttachments(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    List<Long> selectExpiredEmptySessions(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    List<Long> selectExpiredTasks(
            @Param("status") String status,
            @Param("cutoff") LocalDateTime cutoff,
            @Param("limit") int limit);

    List<Long> selectOrphanTraces(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    List<Long> selectOrphanFeedback(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    List<Long> selectOrphanTaskLogs(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    List<Long> selectArchivedTeamRuns(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    TableStatRow tableStat(@Param("table") String table, @Param("cutoff") LocalDateTime cutoff);

    List<String> selectSamples(@Param("table") String table, @Param("cutoff") LocalDateTime cutoff);

    TableStatRow proposalStat(@Param("cutoff") LocalDateTime cutoff);

    AttachmentStatRow attachmentStat(@Param("cutoff") LocalDateTime cutoff);

    int countAttachmentKey(@Param("storageKey") String storageKey);
}
