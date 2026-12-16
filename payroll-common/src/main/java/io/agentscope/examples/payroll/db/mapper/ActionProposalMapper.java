package io.agentscope.examples.payroll.db.mapper;

import io.agentscope.examples.payroll.domain.ActionProposal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code chat_action_proposals} 的语句边界。状态流转全部是条件 UPDATE，
 * 返回 0 表示状态已被并发的另一请求改写，调用方据此保持幂等。
 */
public interface ActionProposalMapper {

    /** 插入参数载体；proposal_id 由调用方生成，无需回填。 */
    final class ProposalInsert {

        private String proposalId;
        private long userId;
        private long sessionId;
        private long messageId;
        private String agentPath;
        private String toolName;
        private String paramsJson;
        private String summary;
        private String riskLevel;
        private String safetySource;
        private String status;
        private String idempotencyKey;
        private String snapshotHash;
        private LocalDateTime createdAt;
        private LocalDateTime expiresAt;
        private long confirmedBy;
        private LocalDateTime confirmedAt;
        private LocalDateTime executedAt;
        private String resultJson;
        private String errorMessage;

        public ProposalInsert() {
        }

        public ProposalInsert(
                String proposalId,
                long userId,
                long sessionId,
                long messageId,
                String agentPath,
                String toolName,
                String paramsJson,
                String summary,
                String riskLevel,
                String safetySource,
                String status,
                String idempotencyKey,
                String snapshotHash,
                LocalDateTime createdAt,
                LocalDateTime expiresAt,
                long confirmedBy,
                LocalDateTime confirmedAt,
                LocalDateTime executedAt,
                String resultJson,
                String errorMessage) {
            this.proposalId = proposalId;
            this.userId = userId;
            this.sessionId = sessionId;
            this.messageId = messageId;
            this.agentPath = agentPath;
            this.toolName = toolName;
            this.paramsJson = paramsJson;
            this.summary = summary;
            this.riskLevel = riskLevel;
            this.safetySource = safetySource;
            this.status = status;
            this.idempotencyKey = idempotencyKey;
            this.snapshotHash = snapshotHash;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
            this.confirmedBy = confirmedBy;
            this.confirmedAt = confirmedAt;
            this.executedAt = executedAt;
            this.resultJson = resultJson;
            this.errorMessage = errorMessage;
        }

        public String getProposalId() {
            return proposalId;
        }

        public void setProposalId(String proposalId) {
            this.proposalId = proposalId;
        }

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public long getSessionId() {
            return sessionId;
        }

        public void setSessionId(long sessionId) {
            this.sessionId = sessionId;
        }

        public long getMessageId() {
            return messageId;
        }

        public void setMessageId(long messageId) {
            this.messageId = messageId;
        }

        public String getAgentPath() {
            return agentPath;
        }

        public void setAgentPath(String agentPath) {
            this.agentPath = agentPath;
        }

        public String getToolName() {
            return toolName;
        }

        public void setToolName(String toolName) {
            this.toolName = toolName;
        }

        public String getParamsJson() {
            return paramsJson;
        }

        public void setParamsJson(String paramsJson) {
            this.paramsJson = paramsJson;
        }

        public String getSummary() {
            return summary;
        }

        public void setSummary(String summary) {
            this.summary = summary;
        }

        public String getRiskLevel() {
            return riskLevel;
        }

        public void setRiskLevel(String riskLevel) {
            this.riskLevel = riskLevel;
        }

        public String getSafetySource() {
            return safetySource;
        }

        public void setSafetySource(String safetySource) {
            this.safetySource = safetySource;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getIdempotencyKey() {
            return idempotencyKey;
        }

        public void setIdempotencyKey(String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
        }

        public String getSnapshotHash() {
            return snapshotHash;
        }

        public void setSnapshotHash(String snapshotHash) {
            this.snapshotHash = snapshotHash;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public void setCreatedAt(LocalDateTime createdAt) {
            this.createdAt = createdAt;
        }

        public LocalDateTime getExpiresAt() {
            return expiresAt;
        }

        public void setExpiresAt(LocalDateTime expiresAt) {
            this.expiresAt = expiresAt;
        }

        public long getConfirmedBy() {
            return confirmedBy;
        }

        public void setConfirmedBy(long confirmedBy) {
            this.confirmedBy = confirmedBy;
        }

        public LocalDateTime getConfirmedAt() {
            return confirmedAt;
        }

        public void setConfirmedAt(LocalDateTime confirmedAt) {
            this.confirmedAt = confirmedAt;
        }

        public LocalDateTime getExecutedAt() {
            return executedAt;
        }

        public void setExecutedAt(LocalDateTime executedAt) {
            this.executedAt = executedAt;
        }

        public String getResultJson() {
            return resultJson;
        }

        public void setResultJson(String resultJson) {
            this.resultJson = resultJson;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public void setErrorMessage(String errorMessage) {
            this.errorMessage = errorMessage;
        }
    }

    int insert(ProposalInsert row);

    ActionProposal find(@Param("proposalId") String proposalId);

    List<ActionProposal> listBySession(@Param("sessionId") long sessionId);

    int confirmPending(
            @Param("proposalId") String proposalId,
            @Param("userId") long userId,
            @Param("idempotencyKey") String idempotencyKey,
            @Param("now") LocalDateTime now);

    int markExecuted(
            @Param("proposalId") String proposalId,
            @Param("resultJson") String resultJson,
            @Param("now") LocalDateTime now);

    int markFailed(
            @Param("proposalId") String proposalId,
            @Param("errorMessage") String errorMessage,
            @Param("now") LocalDateTime now);

    /** PENDING 提案改写成给定终态；取消与过期共用。 */
    int setPendingStatus(@Param("proposalId") String proposalId, @Param("status") String status);

    int expireDue(@Param("sessionId") long sessionId, @Param("now") LocalDateTime now);

    int cancelPendingForSession(@Param("sessionId") long sessionId);

    int deleteBySession(@Param("sessionId") long sessionId);
}
