package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 评测记录只追加表：写入取自增 run_id，列表查询不带大字段 report_json。 */
public interface AgentEvalRunMapper {

    record RunRow(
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

    /** 插入参数载体：record 不可变，自增主键 {@code runId} 回填到这里。 */
    final class RunInsert {

        private final String agentId;
        private final int agentVersionNo;
        private final String promptVersions;
        private final String suite;
        private final int caseCount;
        private final int passCount;
        private final long tokenIn;
        private final long tokenOut;
        private final long durationMs;
        private final String status;
        private final String reportJson;
        private final String createdBy;
        private Long runId;

        public RunInsert(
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
                String createdBy) {
            this.agentId = agentId;
            this.agentVersionNo = agentVersionNo;
            this.promptVersions = promptVersions;
            this.suite = suite;
            this.caseCount = caseCount;
            this.passCount = passCount;
            this.tokenIn = tokenIn;
            this.tokenOut = tokenOut;
            this.durationMs = durationMs;
            this.status = status;
            this.reportJson = reportJson;
            this.createdBy = createdBy;
        }

        public String getAgentId() {
            return agentId;
        }

        public int getAgentVersionNo() {
            return agentVersionNo;
        }

        public String getPromptVersions() {
            return promptVersions;
        }

        public String getSuite() {
            return suite;
        }

        public int getCaseCount() {
            return caseCount;
        }

        public int getPassCount() {
            return passCount;
        }

        public long getTokenIn() {
            return tokenIn;
        }

        public long getTokenOut() {
            return tokenOut;
        }

        public long getDurationMs() {
            return durationMs;
        }

        public String getStatus() {
            return status;
        }

        public String getReportJson() {
            return reportJson;
        }

        public String getCreatedBy() {
            return createdBy;
        }

        public Long getRunId() {
            return runId;
        }

        public void setRunId(Long runId) {
            this.runId = runId;
        }

        public long runId() {
            return runId == null ? 0L : runId;
        }
    }

    void insert(RunInsert row);

    List<RunRow> recent(@Param("agentId") String agentId, @Param("limit") int limit);

    RunRow find(@Param("runId") long runId);

    RunRow latestBefore(
            @Param("agentId") String agentId,
            @Param("suite") String suite,
            @Param("excludeRunId") long excludeRunId);
}
