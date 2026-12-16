package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 团队运行与节点记录的读写；归档只做软删除，审计元数据不物理清除。 */
public interface AgentTeamMapper {

    record RunRow(
            long runId,
            String planId,
            long sessionId,
            long messageId,
            long userId,
            String runMode,
            String taskType,
            String templateId,
            String planJson,
            String catalogSnapshotJson,
            String scoreSnapshotJson,
            String status,
            String fallbackReason,
            Long baselineRunId,
            Long fallbackOfRunId,
            Long retryOfRunId,
            boolean primary,
            long totalMs,
            LocalDateTime createdAt,
            LocalDateTime closedAt,
            LocalDateTime archivedAt,
            LocalDateTime deletedAt) {}

    record RecordRow(
            long recordId,
            long runId,
            String nodeId,
            String stageKey,
            String agentId,
            String agentRole,
            String status,
            int toolCalls,
            int toolErrors,
            Boolean validationPassed,
            int outputChars,
            long durationMs,
            String traceIdsJson,
            String inputDigest,
            String messageJson,
            String errorMessage,
            LocalDateTime createdAt) {}

    record RunRefRow(long sessionId, long messageId) {}

    record ExecutedAgentRow(long messageId, String agentId) {}

    /** 插入参数载体：record 不可变，自增主键 {@code runId} 回填到这里。 */
    final class RunInsert {

        private final String planId;
        private final long sessionId;
        private final long messageId;
        private final long userId;
        private final String runMode;
        private final String taskType;
        private final String templateId;
        private final String planJson;
        private final String catalogSnapshotJson;
        private final String scoreSnapshotJson;
        private final String status;
        private final String fallbackReason;
        private final Long baselineRunId;
        private final Long fallbackOfRunId;
        private final Long retryOfRunId;
        private final boolean primary;
        private final long totalMs;
        private final LocalDateTime createdAt;
        private Long runId;

        public RunInsert(
                String planId,
                long sessionId,
                long messageId,
                long userId,
                String runMode,
                String taskType,
                String templateId,
                String planJson,
                String catalogSnapshotJson,
                String scoreSnapshotJson,
                String status,
                String fallbackReason,
                Long baselineRunId,
                Long fallbackOfRunId,
                Long retryOfRunId,
                boolean primary,
                long totalMs,
                LocalDateTime createdAt) {
            this.planId = planId;
            this.sessionId = sessionId;
            this.messageId = messageId;
            this.userId = userId;
            this.runMode = runMode;
            this.taskType = taskType;
            this.templateId = templateId;
            this.planJson = planJson;
            this.catalogSnapshotJson = catalogSnapshotJson;
            this.scoreSnapshotJson = scoreSnapshotJson;
            this.status = status;
            this.fallbackReason = fallbackReason;
            this.baselineRunId = baselineRunId;
            this.fallbackOfRunId = fallbackOfRunId;
            this.retryOfRunId = retryOfRunId;
            this.primary = primary;
            this.totalMs = totalMs;
            this.createdAt = createdAt;
        }

        public String getPlanId() {
            return planId;
        }

        public long getSessionId() {
            return sessionId;
        }

        public long getMessageId() {
            return messageId;
        }

        public long getUserId() {
            return userId;
        }

        public String getRunMode() {
            return runMode;
        }

        public String getTaskType() {
            return taskType;
        }

        public String getTemplateId() {
            return templateId;
        }

        public String getPlanJson() {
            return planJson;
        }

        public String getCatalogSnapshotJson() {
            return catalogSnapshotJson;
        }

        public String getScoreSnapshotJson() {
            return scoreSnapshotJson;
        }

        public String getStatus() {
            return status;
        }

        public String getFallbackReason() {
            return fallbackReason;
        }

        public Long getBaselineRunId() {
            return baselineRunId;
        }

        public Long getFallbackOfRunId() {
            return fallbackOfRunId;
        }

        public Long getRetryOfRunId() {
            return retryOfRunId;
        }

        public boolean isPrimary() {
            return primary;
        }

        public long getTotalMs() {
            return totalMs;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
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

    /** 插入参数载体：自增主键 {@code recordId} 回填到这里。 */
    final class RecordInsert {

        private final long runId;
        private final String nodeId;
        private final String stageKey;
        private final String agentId;
        private final String agentRole;
        private final String status;
        private final int toolCalls;
        private final int toolErrors;
        private final Boolean validationPassed;
        private final int outputChars;
        private final long durationMs;
        private final String traceIdsJson;
        private final String inputDigest;
        private final String messageJson;
        private final String errorMessage;
        private final LocalDateTime createdAt;
        private Long recordId;

        public RecordInsert(
                long runId,
                String nodeId,
                String stageKey,
                String agentId,
                String agentRole,
                String status,
                int toolCalls,
                int toolErrors,
                Boolean validationPassed,
                int outputChars,
                long durationMs,
                String traceIdsJson,
                String inputDigest,
                String messageJson,
                String errorMessage,
                LocalDateTime createdAt) {
            this.runId = runId;
            this.nodeId = nodeId;
            this.stageKey = stageKey;
            this.agentId = agentId;
            this.agentRole = agentRole;
            this.status = status;
            this.toolCalls = toolCalls;
            this.toolErrors = toolErrors;
            this.validationPassed = validationPassed;
            this.outputChars = outputChars;
            this.durationMs = durationMs;
            this.traceIdsJson = traceIdsJson;
            this.inputDigest = inputDigest;
            this.messageJson = messageJson;
            this.errorMessage = errorMessage;
            this.createdAt = createdAt;
        }

        public long getRunId() {
            return runId;
        }

        public String getNodeId() {
            return nodeId;
        }

        public String getStageKey() {
            return stageKey;
        }

        public String getAgentId() {
            return agentId;
        }

        public String getAgentRole() {
            return agentRole;
        }

        public String getStatus() {
            return status;
        }

        public int getToolCalls() {
            return toolCalls;
        }

        public int getToolErrors() {
            return toolErrors;
        }

        public Boolean getValidationPassed() {
            return validationPassed;
        }

        public int getOutputChars() {
            return outputChars;
        }

        public long getDurationMs() {
            return durationMs;
        }

        public String getTraceIdsJson() {
            return traceIdsJson;
        }

        public String getInputDigest() {
            return inputDigest;
        }

        public String getMessageJson() {
            return messageJson;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public Long getRecordId() {
            return recordId;
        }

        public void setRecordId(Long recordId) {
            this.recordId = recordId;
        }

        public long recordId() {
            return recordId == null ? 0L : recordId;
        }
    }

    void insertRun(RunInsert row);

    int bindMessage(@Param("runId") long runId, @Param("messageId") long messageId);

    int linkFallback(
            @Param("runId") long runId, @Param("fallbackOfRunId") long fallbackOfRunId);

    int finishRun(
            @Param("runId") long runId,
            @Param("status") String status,
            @Param("fallbackReason") String fallbackReason,
            @Param("totalMs") long totalMs,
            @Param("closedAt") LocalDateTime closedAt);

    RunRefRow selectRunRef(@Param("runId") long runId);

    int clearPrimary(
            @Param("sessionId") long sessionId, @Param("messageId") long messageId);

    int setPrimary(@Param("runId") long runId);

    RunRow findRun(@Param("runId") long runId);

    List<RunRow> runs(
            @Param("sessionId") long sessionId, @Param("messageId") long messageId);

    List<RunRow> runsBySession(@Param("sessionId") long sessionId);

    List<RunRow> shadowRunsSince(
            @Param("mode") String mode, @Param("since") LocalDateTime since);

    List<RunRow> recentRuns(
            @Param("since") LocalDateTime since,
            @Param("mode") String mode,
            @Param("status") String status,
            @Param("limit") int limit);

    List<RunRow> findRuns(@Param("runIds") List<Long> runIds);

    RunRow primaryRun(
            @Param("sessionId") long sessionId, @Param("messageId") long messageId);

    void insertRecord(RecordInsert row);

    int attachTraceIds(
            @Param("recordId") long recordId, @Param("traceIdsJson") String traceIdsJson);

    List<RecordRow> records(@Param("runId") long runId);

    List<RecordRow> recordsSince(@Param("since") LocalDateTime since);

    List<ExecutedAgentRow> primaryExecutedAgents(
            @Param("messageIds") List<Long> messageIds,
            @Param("skippedStatus") String skippedStatus);

    int archiveExpired(
            @Param("now") LocalDateTime now, @Param("cutoff") LocalDateTime cutoff);

    /** 会话删除时物理清理节点记录；须先于 {@link #deleteRunsBySession} 执行。 */
    int deleteRecordsBySession(@Param("sessionId") long sessionId);

    int deleteRunsBySession(@Param("sessionId") long sessionId);
}
