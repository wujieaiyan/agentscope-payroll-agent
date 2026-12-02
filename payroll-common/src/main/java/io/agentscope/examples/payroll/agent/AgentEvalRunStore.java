package io.agentscope.examples.payroll.agent;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 智能体效果评测记录（规格 G5）：只由 {@code @Tag("eval")} 用例写入，管理台只读展示。
 *
 * <p>不参与在线保存路径——发布闸门保持纯本地校验；这里只回答「上次评测比这次好还是坏」。
 */
public interface AgentEvalRunStore {

    record NewRun(
            String agentId,
            int agentVersionNo,
            String promptVersions,
            String suite,
            int caseCount,
            int passCount,
            long tokenIn,
            long tokenOut,
            long durationMs,
            String status,
            String reportJson,
            String createdBy) {}

    /** {@code reportJson} 在列表查询中为 null——列表接口不返回大字段，详情按 run_id 单取。 */
    record Run(
            long runId,
            String agentId,
            int agentVersionNo,
            String promptVersions,
            String suite,
            int caseCount,
            int passCount,
            long tokenIn,
            long tokenOut,
            long durationMs,
            String status,
            String createdBy,
            LocalDateTime createdAt,
            String reportJson) {}

    long record(NewRun run);

    /** 按时间倒序；{@code reportJson} 不参与查询，恒为 null。 */
    List<Run> recent(String agentId, int limit);

    Optional<Run> find(long runId);

    /** 同一智能体同一套件的上一条记录（不含 {@code excludeRunId}），用于计算 baseline delta。 */
    Optional<Run> latestBefore(String agentId, String suite, long excludeRunId);
}
