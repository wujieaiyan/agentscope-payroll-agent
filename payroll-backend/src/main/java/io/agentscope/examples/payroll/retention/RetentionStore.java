package io.agentscope.examples.payroll.retention;

import io.agentscope.examples.payroll.db.mapper.RetentionMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 保留任务的批删查询。全部走「先取主键、再按主键删除」两步法：
 * MySQL 8 不支持 {@code DELETE ... WHERE pk IN (SELECT ... LIMIT ?)}，两步法跨 H2/MySQL 通用。
 *
 * <p>表名与主键列只来自本类常量，调用方不能拼接 SQL；实际 SQL 由 {@link RetentionMapper}
 * 的固定分支选择，{@code table} 参数只用于命中分支，不进入语句文本。
 */
public class RetentionStore {

    public static final String PROPOSAL_TERMINAL_STATUSES =
            "('CONFIRMED','REJECTED','EXPIRED','FAILED')";
    public static final List<String> TASK_TERMINAL_STATUSES =
            List.of("SUCCEEDED", "FAILED", "CANCELLED");

    public record TableStat(
            long rows, LocalDateTime earliest, LocalDateTime latest, List<String> samples) {}

    public record AttachmentRow(long id, String storageKey) {}

    public record AttachmentStat(long rows, long files, long bytes) {}

    private final RetentionMapper mapper;

    public RetentionStore(RetentionMapper mapper) {
        this.mapper = mapper;
    }

    public List<Long> selectExpiredIds(
            String table, String pk, String timeColumn, LocalDateTime cutoff, int limit) {
        return mapper.selectExpiredIds(table, cutoff, limit);
    }

    public int deleteByIds(String table, String pk, List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return mapper.deleteByIds(table, ids);
    }

    public List<String> selectExpiredProposalIds(LocalDateTime cutoff, int limit) {
        return mapper.selectExpiredProposalIds(cutoff, limit);
    }

    public int deleteProposals(List<String> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return mapper.deleteProposals(ids);
    }

    /** 过期 PENDING 先批量置 EXPIRED，下一轮再按终态删除，避免待办永久堆积。 */
    public int expirePendingProposals(LocalDateTime cutoff) {
        return mapper.expirePendingProposals(cutoff);
    }

    public List<String> selectOrphanProposalIds(LocalDateTime cutoff, int limit) {
        return mapper.selectOrphanProposalIds(cutoff, limit);
    }

    public List<AttachmentRow> selectExpiredAttachments(LocalDateTime cutoff, int limit) {
        return toAttachmentRows(mapper.selectExpiredAttachments(cutoff, limit));
    }

    public List<AttachmentRow> selectOrphanAttachments(LocalDateTime cutoff, int limit) {
        return toAttachmentRows(mapper.selectOrphanAttachments(cutoff, limit));
    }

    public int deleteAttachments(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return mapper.deleteByIds("chat_attachments", ids);
    }

    public List<Long> selectExpiredEmptySessions(LocalDateTime cutoff, int limit) {
        return mapper.selectExpiredEmptySessions(cutoff, limit);
    }

    public int deleteSessions(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return mapper.deleteByIds("chat_sessions", ids);
    }

    public List<Long> selectExpiredTasks(String status, LocalDateTime cutoff, int limit) {
        return mapper.selectExpiredTasks(status, cutoff, limit);
    }

    public List<Long> selectOrphanTraces(LocalDateTime cutoff, int limit) {
        return mapper.selectOrphanTraces(cutoff, limit);
    }

    public List<Long> selectOrphanFeedback(LocalDateTime cutoff, int limit) {
        return mapper.selectOrphanFeedback(cutoff, limit);
    }

    public List<Long> selectOrphanTaskLogs(LocalDateTime cutoff, int limit) {
        return mapper.selectOrphanTaskLogs(cutoff, limit);
    }

    public List<Long> selectArchivedTeamRuns(LocalDateTime cutoff, int limit) {
        return mapper.selectArchivedTeamRuns(cutoff, limit);
    }

    public int deleteTeamRuns(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return mapper.deleteByIds("agent_team_runs", ids);
    }

    public TableStat tableStat(
            String table, String pk, String timeColumn, LocalDateTime cutoff) {
        RetentionMapper.TableStatRow stat = mapper.tableStat(table, cutoff);
        List<String> samples = new ArrayList<>();
        if (stat.rows() > 0) {
            samples.addAll(mapper.selectSamples(table, cutoff));
        }
        return new TableStat(stat.rows(), stat.earliest(), stat.latest(), samples);
    }

    public TableStat proposalStat(LocalDateTime cutoff) {
        RetentionMapper.TableStatRow stat = mapper.proposalStat(cutoff);
        return new TableStat(stat.rows(), stat.earliest(), stat.latest(), List.of());
    }

    public AttachmentStat attachmentStat(LocalDateTime cutoff) {
        RetentionMapper.AttachmentStatRow stat = mapper.attachmentStat(cutoff);
        return new AttachmentStat(stat.rows(), stat.rows(), stat.bytes());
    }

    public boolean attachmentKeyExists(String storageKey) {
        return mapper.countAttachmentKey(storageKey) > 0;
    }

    private static List<AttachmentRow> toAttachmentRows(
            List<RetentionMapper.AttachmentRow> rows) {
        List<AttachmentRow> mapped = new ArrayList<>(rows.size());
        for (RetentionMapper.AttachmentRow row : rows) {
            mapped.add(new AttachmentRow(row.id(), row.storageKey()));
        }
        return mapped;
    }
}
