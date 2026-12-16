package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 轮次表与围栏计数器。轮次的创建、心跳、收尾与围栏自增均为单语句，
 * 事务边界仍由 {@code JdbcChatTurnStore} 提供。
 */
public interface ChatTurnMapper {

    record TurnRow(
            String turnId,
            long sessionId,
            long userId,
            long userMessageId,
            long assistantMessageId,
            String status,
            String ownerNode,
            long fencingToken,
            long lastSeq,
            String errorMessage,
            LocalDateTime startedAt,
            LocalDateTime updatedAt,
            LocalDateTime heartbeatAt,
            LocalDateTime deadlineAt,
            LocalDateTime finishedAt) {}

    /** 插入载体；turn_id 由调用方生成，无需回填。 */
    final class TurnInsert {

        private String turnId;
        private long sessionId;
        private long userId;
        private long userMessageId;
        private long assistantMessageId;
        private String status;
        private String ownerNode;
        private long fencingToken;
        private long lastSeq;
        private String errorMessage;
        private LocalDateTime startedAt;
        private LocalDateTime updatedAt;
        private LocalDateTime heartbeatAt;
        private LocalDateTime deadlineAt;
        private LocalDateTime finishedAt;
        private String clientRequestId;

        public TurnInsert() {
        }

        public TurnInsert(
                String turnId,
                long sessionId,
                long userId,
                long userMessageId,
                long assistantMessageId,
                String status,
                String ownerNode,
                long fencingToken,
                long lastSeq,
                String errorMessage,
                LocalDateTime startedAt,
                LocalDateTime updatedAt,
                LocalDateTime heartbeatAt,
                LocalDateTime deadlineAt,
                LocalDateTime finishedAt,
                String clientRequestId) {
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.userId = userId;
            this.userMessageId = userMessageId;
            this.assistantMessageId = assistantMessageId;
            this.status = status;
            this.ownerNode = ownerNode;
            this.fencingToken = fencingToken;
            this.lastSeq = lastSeq;
            this.errorMessage = errorMessage;
            this.startedAt = startedAt;
            this.updatedAt = updatedAt;
            this.heartbeatAt = heartbeatAt;
            this.deadlineAt = deadlineAt;
            this.finishedAt = finishedAt;
            this.clientRequestId = clientRequestId;
        }

        public String getTurnId() {
            return turnId;
        }

        public void setTurnId(String turnId) {
            this.turnId = turnId;
        }

        public long getSessionId() {
            return sessionId;
        }

        public void setSessionId(long sessionId) {
            this.sessionId = sessionId;
        }

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public long getUserMessageId() {
            return userMessageId;
        }

        public void setUserMessageId(long userMessageId) {
            this.userMessageId = userMessageId;
        }

        public long getAssistantMessageId() {
            return assistantMessageId;
        }

        public void setAssistantMessageId(long assistantMessageId) {
            this.assistantMessageId = assistantMessageId;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getOwnerNode() {
            return ownerNode;
        }

        public void setOwnerNode(String ownerNode) {
            this.ownerNode = ownerNode;
        }

        public long getFencingToken() {
            return fencingToken;
        }

        public void setFencingToken(long fencingToken) {
            this.fencingToken = fencingToken;
        }

        public long getLastSeq() {
            return lastSeq;
        }

        public void setLastSeq(long lastSeq) {
            this.lastSeq = lastSeq;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public void setErrorMessage(String errorMessage) {
            this.errorMessage = errorMessage;
        }

        public LocalDateTime getStartedAt() {
            return startedAt;
        }

        public void setStartedAt(LocalDateTime startedAt) {
            this.startedAt = startedAt;
        }

        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }

        public void setUpdatedAt(LocalDateTime updatedAt) {
            this.updatedAt = updatedAt;
        }

        public LocalDateTime getHeartbeatAt() {
            return heartbeatAt;
        }

        public void setHeartbeatAt(LocalDateTime heartbeatAt) {
            this.heartbeatAt = heartbeatAt;
        }

        public LocalDateTime getDeadlineAt() {
            return deadlineAt;
        }

        public void setDeadlineAt(LocalDateTime deadlineAt) {
            this.deadlineAt = deadlineAt;
        }

        public LocalDateTime getFinishedAt() {
            return finishedAt;
        }

        public void setFinishedAt(LocalDateTime finishedAt) {
            this.finishedAt = finishedAt;
        }

        public String getClientRequestId() {
            return clientRequestId;
        }

        public void setClientRequestId(String clientRequestId) {
            this.clientRequestId = clientRequestId;
        }
    }

    int insertTurn(TurnInsert row);

    TurnRow findByRequestId(
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId);

    TurnRow find(@Param("turnId") String turnId);

    TurnRow findRunning(@Param("sessionId") long sessionId);

    List<TurnRow> recent(@Param("sessionId") long sessionId, @Param("limit") int limit);

    long maxFencing(@Param("sessionId") long sessionId);

    int incrementFencing(@Param("sessionId") long sessionId, @Param("floor") long floor);

    int insertFencing(@Param("sessionId") long sessionId, @Param("token") long token);

    Long readFencing(@Param("sessionId") long sessionId);

    int updateLastSeq(
            @Param("turnId") String turnId,
            @Param("fencingToken") long fencingToken,
            @Param("seq") long seq,
            @Param("now") LocalDateTime now);

    int finish(
            @Param("turnId") String turnId,
            @Param("fencingToken") long fencingToken,
            @Param("status") String status,
            @Param("assistantMessageId") long assistantMessageId,
            @Param("errorMessage") String errorMessage,
            @Param("now") LocalDateTime now);

    int heartbeat(
            @Param("turnId") String turnId,
            @Param("fencingToken") long fencingToken,
            @Param("now") LocalDateTime now);

    List<TurnRow> findStaleRunning(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    int expireOrphanedRunning(@Param("reason") String reason, @Param("now") LocalDateTime now);

    int expireStale(
            @Param("reason") String reason,
            @Param("now") LocalDateTime now,
            @Param("cutoff") LocalDateTime cutoff);

    int expireOverdueRunning(@Param("reason") String reason, @Param("now") LocalDateTime now);

    int cleanup(@Param("cutoff") LocalDateTime cutoff);

    int deleteBySession(@Param("sessionId") long sessionId);
}
