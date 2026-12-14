package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 对话主表（会话 / 消息 / 工具追溯）的语句边界。
 *
 * <p>JSON 列的编解码留在 store：Mapper 只收发字符串，不感知 Jackson 与领域对象，
 * 结果行一律用 record 承载，便于在 store 里做容错映射（损坏快照按无记录处理）。
 */
public interface ChatMapper {

    record SessionRow(
            long sessionId,
            long userId,
            String title,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            int messageCount,
            String lastMessage) {}

    record SearchRow(
            long sessionId,
            String title,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            int messageCount,
            int matchCount) {}

    record MatchRow(
            long messageId,
            long sessionId,
            String role,
            String content,
            LocalDateTime createdAt) {}

    record MessageRow(
            long messageId,
            long sessionId,
            String role,
            String content,
            String toolsJson,
            String model,
            String routingJson,
            String citationsJson,
            LocalDateTime createdAt) {}

    record TraceRow(
            long traceId,
            long messageId,
            long sessionId,
            String toolCallId,
            String toolName,
            String agent,
            Long runId,
            String nodeId,
            String argsJson,
            String resultJson,
            boolean truncated,
            String resultState,
            long durationMs,
            String employeesJson,
            String period,
            String department,
            String amountsJson,
            LocalDateTime createdAt) {}

    record ContextRow(String contextSummary, int contextTurns, Long contextThroughMessageId) {}

    /** 插入参数载体：record 不可变，自增主键 {@code sessionId} 回填到这里。 */
    final class SessionInsert {

        private final long userId;
        private final String title;
        private final LocalDateTime createdAt;
        private final LocalDateTime updatedAt;
        private Long sessionId;

        public SessionInsert(long userId, String title, LocalDateTime createdAt, LocalDateTime updatedAt) {
            this.userId = userId;
            this.title = title;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public long getUserId() {
            return userId;
        }

        public String getTitle() {
            return title;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }

        public Long getSessionId() {
            return sessionId;
        }

        public void setSessionId(Long sessionId) {
            this.sessionId = sessionId;
        }

        public long sessionId() {
            return sessionId == null ? 0L : sessionId;
        }
    }

    /** 插入参数载体：自增主键 {@code messageId} 回填到这里；可空列由 store 决定传 null。 */
    final class MessageInsert {

        private final long sessionId;
        private final String role;
        private final String content;
        private final String toolsJson;
        private final String model;
        private final String routingJson;
        private final String turnId;
        private final String citationsJson;
        private final LocalDateTime createdAt;
        private Long messageId;

        public MessageInsert(
                long sessionId,
                String role,
                String content,
                String toolsJson,
                String model,
                String routingJson,
                String turnId,
                String citationsJson,
                LocalDateTime createdAt) {
            this.sessionId = sessionId;
            this.role = role;
            this.content = content;
            this.toolsJson = toolsJson;
            this.model = model;
            this.routingJson = routingJson;
            this.turnId = turnId;
            this.citationsJson = citationsJson;
            this.createdAt = createdAt;
        }

        public long getSessionId() {
            return sessionId;
        }

        public String getRole() {
            return role;
        }

        public String getContent() {
            return content;
        }

        public String getToolsJson() {
            return toolsJson;
        }

        public String getModel() {
            return model;
        }

        public String getRoutingJson() {
            return routingJson;
        }

        public String getTurnId() {
            return turnId;
        }

        public String getCitationsJson() {
            return citationsJson;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public Long getMessageId() {
            return messageId;
        }

        public void setMessageId(Long messageId) {
            this.messageId = messageId;
        }

        public long messageId() {
            return messageId == null ? 0L : messageId;
        }
    }

    /** 插入参数载体：自增主键 {@code traceId} 回填到这里。 */
    final class TraceInsert {

        private final long messageId;
        private final long sessionId;
        private final String toolCallId;
        private final String toolName;
        private final String agent;
        private final Long runId;
        private final String nodeId;
        private final String argsJson;
        private final String resultJson;
        private final boolean truncated;
        private final String resultState;
        private final long durationMs;
        private final String employeesJson;
        private final String period;
        private final String department;
        private final String amountsJson;
        private final LocalDateTime createdAt;
        private Long traceId;

        public TraceInsert(
                long messageId,
                long sessionId,
                String toolCallId,
                String toolName,
                String agent,
                Long runId,
                String nodeId,
                String argsJson,
                String resultJson,
                boolean truncated,
                String resultState,
                long durationMs,
                String employeesJson,
                String period,
                String department,
                String amountsJson,
                LocalDateTime createdAt) {
            this.messageId = messageId;
            this.sessionId = sessionId;
            this.toolCallId = toolCallId;
            this.toolName = toolName;
            this.agent = agent;
            this.runId = runId;
            this.nodeId = nodeId;
            this.argsJson = argsJson;
            this.resultJson = resultJson;
            this.truncated = truncated;
            this.resultState = resultState;
            this.durationMs = durationMs;
            this.employeesJson = employeesJson;
            this.period = period;
            this.department = department;
            this.amountsJson = amountsJson;
            this.createdAt = createdAt;
        }

        public long getMessageId() {
            return messageId;
        }

        public long getSessionId() {
            return sessionId;
        }

        public String getToolCallId() {
            return toolCallId;
        }

        public String getToolName() {
            return toolName;
        }

        public String getAgent() {
            return agent;
        }

        public Long getRunId() {
            return runId;
        }

        public String getNodeId() {
            return nodeId;
        }

        public String getArgsJson() {
            return argsJson;
        }

        public String getResultJson() {
            return resultJson;
        }

        public boolean isTruncated() {
            return truncated;
        }

        public String getResultState() {
            return resultState;
        }

        public long getDurationMs() {
            return durationMs;
        }

        public String getEmployeesJson() {
            return employeesJson;
        }

        public String getPeriod() {
            return period;
        }

        public String getDepartment() {
            return department;
        }

        public String getAmountsJson() {
            return amountsJson;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public Long getTraceId() {
            return traceId;
        }

        public void setTraceId(Long traceId) {
            this.traceId = traceId;
        }

        public long traceId() {
            return traceId == null ? 0L : traceId;
        }
    }

    void insertSession(SessionInsert row);

    List<SessionRow> sessionsByUser(@Param("userId") long userId);

    List<SessionRow> allSessions();

    SessionRow findSession(@Param("sessionId") long sessionId);

    List<SearchRow> searchSessions(
            @Param("userId") long userId,
            @Param("pattern") String pattern,
            @Param("limit") int limit);

    List<MatchRow> searchMatches(
            @Param("sessionIds") List<Long> sessionIds, @Param("pattern") String pattern);

    int renameSession(
            @Param("sessionId") long sessionId,
            @Param("title") String title,
            @Param("updatedAt") LocalDateTime updatedAt);

    int touchSession(
            @Param("sessionId") long sessionId, @Param("updatedAt") LocalDateTime updatedAt);

    int deleteSession(@Param("sessionId") long sessionId);

    String sessionPersona(@Param("sessionId") long sessionId);

    int savePersona(
            @Param("sessionId") long sessionId,
            @Param("persona") String persona,
            @Param("updatedAt") LocalDateTime updatedAt);

    String sessionAgentDefinitionSig(@Param("sessionId") long sessionId);

    int saveAgentDefinitionSig(
            @Param("sessionId") long sessionId, @Param("signature") String signature);

    String sessionKbSeriesIds(@Param("sessionId") long sessionId);

    int saveKbSeriesIds(
            @Param("sessionId") long sessionId,
            @Param("kbSeriesIds") String kbSeriesIds,
            @Param("updatedAt") LocalDateTime updatedAt);

    ContextRow contextRow(@Param("sessionId") long sessionId);

    int saveContext(
            @Param("sessionId") long sessionId,
            @Param("summary") String summary,
            @Param("turns") int turns,
            @Param("throughMessageId") long throughMessageId,
            @Param("updatedAt") LocalDateTime updatedAt);

    int clearSessionContext(@Param("sessionId") long sessionId);

    void insertMessage(MessageInsert row);

    Long findMessageIdByTurn(@Param("turnId") String turnId);

    List<MessageRow> messagesBySession(@Param("sessionId") long sessionId);

    MessageRow findMessage(
            @Param("sessionId") long sessionId, @Param("messageId") long messageId);

    int userTurnCount(@Param("sessionId") long sessionId);

    List<MessageRow> messagesAfter(
            @Param("sessionId") long sessionId,
            @Param("boundId") long boundId,
            @Param("limit") int limit);

    List<MessageRow> messagesBefore(
            @Param("sessionId") long sessionId,
            @Param("boundId") long boundId,
            @Param("limit") int limit);

    String lastAssistantCitations(
            @Param("sessionId") long sessionId, @Param("role") String role);

    int deleteMessagesBySession(@Param("sessionId") long sessionId);

    int deleteTracesBySession(@Param("sessionId") long sessionId);

    /** 幂等冲突补偿：删掉本次刚插入的用户消息，避免重复请求留下孤儿。 */
    int deleteMessageById(@Param("messageId") long messageId);

    void insertTrace(TraceInsert row);

    List<TraceRow> tracesForRun(@Param("runId") long runId);

    List<TraceRow> tracesByMessage(
            @Param("sessionId") long sessionId, @Param("messageId") long messageId);
}
