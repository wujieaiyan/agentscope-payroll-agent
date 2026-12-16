package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper.RecordInsert;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper.RecordRow;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper.RunInsert;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper.RunRefRow;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper.RunRow;
import io.agentscope.examples.payroll.domain.AgentRunRecord;
import io.agentscope.examples.payroll.domain.AgentTeamRun;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 团队运行与节点记录的仓储；归档只做软删除，审计元数据不物理清除。 */
public class JdbcAgentTeamStore {

    private static final int CHUNK_SIZE = 500;

    private final AgentTeamMapper mapper;

    public JdbcAgentTeamStore(AgentTeamMapper mapper) {
        this.mapper = mapper;
    }

    public long createRun(AgentTeamRun run) {
        LocalDateTime now = run.createdAt() == null ? LocalDateTime.now() : run.createdAt();
        RunInsert insert =
                new RunInsert(
                        run.planId(),
                        run.sessionId(),
                        run.messageId(),
                        run.userId(),
                        run.mode(),
                        run.taskType(),
                        run.templateId(),
                        run.planJson(),
                        run.catalogSnapshotJson(),
                        run.scoreSnapshotJson(),
                        run.status(),
                        run.fallbackReason(),
                        run.baselineRunId(),
                        run.fallbackOfRunId(),
                        run.retryOfRunId(),
                        run.primary(),
                        run.totalMs(),
                        now);
        try {
            mapper.insertRun(insert);
            return insert.runId();
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存团队运行失败：" + e.getMessage(), e);
        }
    }

    /** 助手消息落库后回填 message_id，聊天页即可从消息反查运行。 */
    public void bindMessage(long runId, long messageId) {
        try {
            mapper.bindMessage(runId, messageId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("绑定团队运行消息失败：" + e.getMessage(), e);
        }
    }

    /** 回退运行指向实际执行的静态运行，构成可追溯的回退链路。 */
    public void linkFallback(long runId, long fallbackOfRunId) {
        try {
            mapper.linkFallback(runId, fallbackOfRunId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("记录回退链路失败：" + e.getMessage(), e);
        }
    }

    public void finishRun(long runId, String status, String fallbackReason, long totalMs) {
        try {
            mapper.finishRun(runId, status, fallbackReason, Math.max(0, totalMs), LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新团队运行状态失败：" + e.getMessage(), e);
        }
    }

    /** 同一消息只保留一条主运行，供聊天页展示；影子/回退/重试仍可按消息查询。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void markPrimary(long runId) {
        try {
            RunRefRow ref = mapper.selectRunRef(runId);
            if (ref == null) {
                throw new IllegalArgumentException("团队运行不存在：" + runId);
            }
            mapper.clearPrimary(ref.sessionId(), ref.messageId());
            mapper.setPrimary(runId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("设置主运行失败：" + e.getMessage(), e);
        }
    }

    public Optional<AgentTeamRun> findRun(long runId) {
        try {
            return Optional.ofNullable(mapper.findRun(runId)).map(JdbcAgentTeamStore::toRun);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询团队运行失败：" + e.getMessage(), e);
        }
    }

    /** 某条消息下的全部未归档运行，新的在前。 */
    public List<AgentTeamRun> runs(long sessionId, long messageId) {
        try {
            return mapper.runs(sessionId, messageId).stream()
                    .map(JdbcAgentTeamStore::toRun)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询消息团队运行失败：" + e.getMessage(), e);
        }
    }

    public List<AgentTeamRun> runsBySession(long sessionId) {
        try {
            return mapper.runsBySession(sessionId).stream()
                    .map(JdbcAgentTeamStore::toRun)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询会话团队运行失败：" + e.getMessage(), e);
        }
    }

    /** 统计窗口内的影子运行，新的在前；只读审计用。 */
    public List<AgentTeamRun> shadowRunsSince(LocalDateTime since) {
        try {
            return mapper.shadowRunsSince(AgentTeamRun.MODE_SHADOW, since).stream()
                    .map(JdbcAgentTeamStore::toRun)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询影子运行失败：" + e.getMessage(), e);
        }
    }

    /** 管理台团队页签：指定时间窗内的运行，按模式/状态过滤，新的在前。 */
    public List<AgentTeamRun> recentRuns(
            LocalDateTime since, String mode, String status, int limit) {
        String modeFilter = mode == null || mode.isBlank() ? null : mode.trim();
        String statusFilter = status == null || status.isBlank() ? null : status.trim();
        int safeLimit = Math.max(1, Math.min(limit, 500));
        try {
            return mapper.recentRuns(since, modeFilter, statusFilter, safeLimit).stream()
                    .map(JdbcAgentTeamStore::toRun)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询近期团队运行失败：" + e.getMessage(), e);
        }
    }

    /** 批量读取运行，供影子报告对齐基线；不存在的 id 忽略。 */
    public List<AgentTeamRun> findRuns(Collection<Long> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(new LinkedHashSet<>(runIds));
        List<AgentTeamRun> runs = new ArrayList<>();
        try {
            for (int start = 0; start < ids.size(); start += CHUNK_SIZE) {
                List<Long> chunk = ids.subList(start, Math.min(start + CHUNK_SIZE, ids.size()));
                mapper.findRuns(chunk).stream().map(JdbcAgentTeamStore::toRun).forEach(runs::add);
            }
        } catch (DataAccessException e) {
            throw new IllegalStateException("批量查询团队运行失败：" + e.getMessage(), e);
        }
        return List.copyOf(runs);
    }

    public Optional<AgentTeamRun> primaryRun(long sessionId, long messageId) {
        try {
            return Optional.ofNullable(mapper.primaryRun(sessionId, messageId))
                    .map(JdbcAgentTeamStore::toRun);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询主运行失败：" + e.getMessage(), e);
        }
    }

    public long appendRecord(AgentRunRecord record) {
        LocalDateTime now = record.createdAt() == null ? LocalDateTime.now() : record.createdAt();
        RecordInsert insert =
                new RecordInsert(
                        record.runId(),
                        record.nodeId(),
                        record.stageKey(),
                        record.agentId(),
                        record.role(),
                        record.status(),
                        Math.max(0, record.toolCalls()),
                        Math.max(0, record.toolErrors()),
                        record.validationPassed(),
                        Math.max(0, record.outputChars()),
                        Math.max(0, record.durationMs()),
                        record.traceIds().isEmpty() ? null : JsonSupport.toJson(record.traceIds()),
                        record.inputDigest(),
                        record.messageJson(),
                        record.errorMessage(),
                        now);
        try {
            mapper.insertRecord(insert);
            return insert.recordId();
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存节点运行记录失败：" + e.getMessage(), e);
        }
    }

    /** 消息落库后回填本次节点产生 trace_id，保证 message → run → node → trace 链路完整。 */
    public void attachTraceIds(long recordId, List<Long> traceIds) {
        String json =
                traceIds == null || traceIds.isEmpty()
                        ? null
                        : JsonSupport.toJson(List.copyOf(traceIds));
        try {
            mapper.attachTraceIds(recordId, json);
        } catch (DataAccessException e) {
            throw new IllegalStateException("回填节点追溯失败：" + e.getMessage(), e);
        }
    }

    public List<AgentRunRecord> records(long runId) {
        try {
            return mapper.records(runId).stream().map(JdbcAgentTeamStore::toRecord).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询节点运行记录失败：" + e.getMessage(), e);
        }
    }

    /** 统计窗口内的节点记录，新的在前；已归档运行不计入评分。 */
    public List<AgentRunRecord> recordsSince(LocalDateTime since) {
        try {
            return mapper.recordsSince(since).stream().map(JdbcAgentTeamStore::toRecord).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询统计窗口节点记录失败：" + e.getMessage(), e);
        }
    }

    /** 反馈消息对应的主运行中真正执行过的智能体，SKIPPED 节点不计入。 */
    public Map<Long, Set<String>> primaryExecutedAgents(Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Set<String>> result = new LinkedHashMap<>();
        List<Long> ids = new ArrayList<>(new LinkedHashSet<>(messageIds));
        try {
            for (int start = 0; start < ids.size(); start += CHUNK_SIZE) {
                List<Long> chunk = ids.subList(start, Math.min(start + CHUNK_SIZE, ids.size()));
                for (var row : mapper.primaryExecutedAgents(chunk, AgentRunRecord.STATUS_SKIPPED)) {
                    result.computeIfAbsent(row.messageId(), key -> new LinkedHashSet<>())
                            .add(row.agentId());
                }
            }
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询反馈关联智能体失败：" + e.getMessage(), e);
        }
        return result;
    }

    /** 超过保留期的运行软删除；节点记录保留，供审计按 run_id 继续追溯。 */
    public int archiveExpired(int retentionDays) {
        int days = Math.max(1, retentionDays);
        LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
        try {
            return mapper.archiveExpired(LocalDateTime.now(), cutoff);
        } catch (DataAccessException e) {
            throw new IllegalStateException("归档过期团队运行失败：" + e.getMessage(), e);
        }
    }

    private static AgentTeamRun toRun(RunRow row) {
        return new AgentTeamRun(
                row.runId(),
                row.planId(),
                row.sessionId(),
                row.messageId(),
                row.userId(),
                row.runMode(),
                row.taskType(),
                row.templateId(),
                row.planJson(),
                row.catalogSnapshotJson(),
                row.scoreSnapshotJson(),
                row.status(),
                row.fallbackReason(),
                row.baselineRunId(),
                row.fallbackOfRunId(),
                row.retryOfRunId(),
                row.primary(),
                row.totalMs(),
                row.createdAt(),
                row.closedAt(),
                row.archivedAt(),
                row.deletedAt());
    }

    private static AgentRunRecord toRecord(RecordRow row) {
        String traceIdsJson = row.traceIdsJson();
        List<Long> traceIds =
                traceIdsJson == null || traceIdsJson.isBlank()
                        ? List.of()
                        : JsonSupport.fromJson(traceIdsJson, new TypeReference<List<Long>>() {});
        return new AgentRunRecord(
                row.recordId(),
                row.runId(),
                row.nodeId(),
                row.stageKey(),
                row.agentId(),
                row.agentRole(),
                row.status(),
                row.toolCalls(),
                row.toolErrors(),
                row.validationPassed(),
                row.outputChars(),
                row.durationMs(),
                traceIds,
                row.inputDigest(),
                row.messageJson(),
                row.errorMessage(),
                row.createdAt());
    }
}
