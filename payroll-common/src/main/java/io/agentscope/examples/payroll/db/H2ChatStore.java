package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.examples.payroll.domain.ActionProposal;
import io.agentscope.examples.payroll.domain.ChatContextSnapshot;
import io.agentscope.examples.payroll.domain.ChatAttachmentRef;
import io.agentscope.examples.payroll.domain.ChatMessage;
import io.agentscope.examples.payroll.domain.ChatRouting;
import io.agentscope.examples.payroll.domain.ChatSearchMatch;
import io.agentscope.examples.payroll.domain.ChatSearchResponse;
import io.agentscope.examples.payroll.domain.ChatSearchResult;
import io.agentscope.examples.payroll.domain.ChatSession;
import io.agentscope.examples.payroll.domain.ChatToolTrace;
import io.agentscope.examples.payroll.domain.Citation;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.repository.ChatContextStore;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** 对话窗口与消息的 H2 持久化；所有查询都带 user_id，保证跨用户隔离。 */
public final class H2ChatStore implements ChatContextStore {

    public static final String ROLE_USER = "USER";
    public static final String ROLE_ASSISTANT = "ASSISTANT";
    public static final String ROLE_ERROR = "ERROR";

    private static final int SNIPPET_BEFORE = 24;
    private static final int SNIPPET_AFTER = 40;
    private static final int SNIPPET_MAX = 120;

    private static final String SESSION_SELECT =
            """
            SELECT s.session_id, s.user_id, s.title, s.created_at, s.updated_at,
                   (SELECT COUNT(*) FROM chat_messages m WHERE m.session_id = s.session_id)
                       AS message_count,
                   (SELECT m.content FROM chat_messages m
                    WHERE m.session_id = s.session_id
                    ORDER BY m.message_id DESC LIMIT 1) AS last_message
            FROM chat_sessions s
            """;

    private final PayrollDatabase database;
    private final H2ActionProposalStore proposalStore;

    public H2ChatStore(PayrollDatabase database, H2ActionProposalStore proposalStore) {
        this.database = database;
        this.proposalStore = proposalStore;
    }

    public ChatSession create(long userId, String title) {
        String sql =
                """
                INSERT INTO chat_sessions (user_id, title, created_at, updated_at)
                VALUES (?, ?, ?, ?)
                """;
        long id;
        LocalDateTime now = LocalDateTime.now();
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setLong(1, userId);
            statement.setString(2, title);
            statement.setObject(3, now);
            statement.setObject(4, now);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                keys.next();
                id = keys.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("创建会话失败：" + e.getMessage(), e);
        }
        return find(id).orElseThrow();
    }

    public List<ChatSession> sessions(long userId) {
        String sql =
                SESSION_SELECT
                        + " WHERE s.user_id = ? ORDER BY s.updated_at DESC, s.session_id DESC";
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                List<ChatSession> sessions = new ArrayList<>();
                while (rs.next()) {
                    sessions.add(mapSession(rs));
                }
                return List.copyOf(sessions);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询会话失败：" + e.getMessage(), e);
        }
    }

    /**
     * 按标题或正文检索当前用户的会话；正文只查 USER/ASSISTANT，每个会话最多返回两条片段。
     */
    public ChatSearchResponse search(long userId, String keyword, int limit) {
        String raw = keyword == null ? "" : keyword.trim();
        if (raw.isEmpty() || limit <= 0) {
            return new ChatSearchResponse(List.of(), false);
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        String pattern = "%" + escapeLike(lower) + "%";
        List<SessionHit> hits = new ArrayList<>();
        String sql =
                """
                SELECT s.session_id, s.title, s.created_at, s.updated_at,
                       (SELECT COUNT(*) FROM chat_messages m WHERE m.session_id = s.session_id)
                           AS message_count,
                       (SELECT COUNT(*) FROM chat_messages m
                        WHERE m.session_id = s.session_id
                          AND m.role IN ('USER','ASSISTANT')
                          AND LOWER(m.content) LIKE ? ESCAPE '!') AS match_count
                FROM chat_sessions s
                WHERE s.user_id = ?
                  AND (LOWER(s.title) LIKE ? ESCAPE '!'
                       OR EXISTS (SELECT 1 FROM chat_messages m
                                  WHERE m.session_id = s.session_id
                                    AND m.role IN ('USER','ASSISTANT')
                                    AND LOWER(m.content) LIKE ? ESCAPE '!'))
                ORDER BY s.updated_at DESC, s.session_id DESC
                LIMIT ?
                """;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, pattern);
            statement.setLong(2, userId);
            statement.setString(3, pattern);
            statement.setString(4, pattern);
            statement.setInt(5, limit + 1);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String title = rs.getString("title");
                    ChatSession session =
                            new ChatSession(
                                    rs.getLong("session_id"),
                                    userId,
                                    title,
                                    rs.getObject("created_at", LocalDateTime.class),
                                    rs.getObject("updated_at", LocalDateTime.class),
                                    rs.getInt("message_count"),
                                    null);
                    boolean titleMatched =
                            title != null && title.toLowerCase(Locale.ROOT).contains(lower);
                    hits.add(new SessionHit(session, rs.getInt("match_count"), titleMatched));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("检索会话失败：" + e.getMessage(), e);
        }
        boolean hasMore = hits.size() > limit;
        if (hasMore) {
            hits = new ArrayList<>(hits.subList(0, limit));
        }
        if (hits.isEmpty()) {
            return new ChatSearchResponse(List.of(), false);
        }

        Map<Long, List<ChatSearchMatch>> matches = loadMatches(hits, pattern, lower);
        List<ChatSearchResult> results = new ArrayList<>(hits.size());
        for (SessionHit hit : hits) {
            ChatSession session = hit.session();
            results.add(
                    new ChatSearchResult(
                            session.id(),
                            session.title(),
                            session.createdAt(),
                            session.updatedAt(),
                            session.messageCount(),
                            hit.matchCount(),
                            hit.titleMatched(),
                            matches.getOrDefault(session.id(), List.of())));
        }
        return new ChatSearchResponse(results, hasMore);
    }

    private Map<Long, List<ChatSearchMatch>> loadMatches(
            List<SessionHit> hits, String pattern, String lower) {
        String placeholders = String.join(",", Collections.nCopies(hits.size(), "?"));
        String sql =
                """
                SELECT t.message_id, t.session_id, t.role, t.content, t.created_at
                FROM (
                    SELECT m.message_id, m.session_id, m.role, m.content, m.created_at,
                           ROW_NUMBER() OVER (
                               PARTITION BY m.session_id ORDER BY m.message_id DESC) AS rn
                    FROM chat_messages m
                    WHERE m.session_id IN (%s)
                      AND m.role IN ('USER','ASSISTANT')
                      AND LOWER(m.content) LIKE ? ESCAPE '!'
                ) t
                WHERE t.rn <= 2
                ORDER BY t.session_id, t.message_id DESC
                """
                        .formatted(placeholders);
        Map<Long, List<ChatSearchMatch>> matches = new HashMap<>();
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (SessionHit hit : hits) {
                statement.setLong(index++, hit.session().id());
            }
            statement.setString(index, pattern);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    long sessionId = rs.getLong("session_id");
                    matches.computeIfAbsent(sessionId, key -> new ArrayList<>())
                            .add(
                                    new ChatSearchMatch(
                                            rs.getLong("message_id"),
                                            rs.getString("role"),
                                            snippet(rs.getString("content"), lower),
                                            rs.getObject("created_at", LocalDateTime.class)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("检索会话片段失败：" + e.getMessage(), e);
        }
        return matches;
    }

    private static String escapeLike(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String snippet(String content, String lower) {
        String normalized = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        if (normalized.isEmpty()) {
            return "";
        }
        int index = normalized.toLowerCase(Locale.ROOT).indexOf(lower);
        if (index < 0) {
            return normalized.length() <= SNIPPET_MAX
                    ? normalized
                    : normalized.substring(0, SNIPPET_MAX - 1) + "…";
        }
        int start = Math.max(0, index - SNIPPET_BEFORE);
        int end = Math.min(normalized.length(), index + lower.length() + SNIPPET_AFTER);
        String piece = normalized.substring(start, end);
        if (start > 0) {
            piece = "…" + piece;
        }
        if (end < normalized.length()) {
            piece = piece + "…";
        }
        return piece.length() <= SNIPPET_MAX ? piece : piece.substring(0, SNIPPET_MAX - 1) + "…";
    }

    /** 全部会话，仅用于管理员重建向量索引。 */
    public List<ChatSession> allSessions() {
        String sql = SESSION_SELECT + " ORDER BY s.user_id, s.session_id";
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            List<ChatSession> sessions = new ArrayList<>();
            while (rs.next()) {
                sessions.add(mapSession(rs));
            }
            return List.copyOf(sessions);
        } catch (SQLException e) {
            throw new IllegalStateException("查询全部会话失败：" + e.getMessage(), e);
        }
    }

    public Optional<ChatSession> find(long sessionId) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                SESSION_SELECT + " WHERE s.session_id = ?")) {
            statement.setLong(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(mapSession(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询会话失败：" + e.getMessage(), e);
        }
    }

    public ChatSession requireOwned(long sessionId, long userId) {
        ChatSession session =
                find(sessionId).orElseThrow(() -> new PayrollException("会话不存在或无权访问"));
        if (session.userId() != userId) {
            throw new PayrollException("会话不存在或无权访问");
        }
        return session;
    }

    public void rename(long sessionId, String title) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "UPDATE chat_sessions SET title = ?, updated_at = ? WHERE session_id = ?")) {
            statement.setString(1, title);
            statement.setObject(2, LocalDateTime.now());
            statement.setLong(3, sessionId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("重命名会话失败：" + e.getMessage(), e);
        }
    }

    public void touch(long sessionId) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "UPDATE chat_sessions SET updated_at = ? WHERE session_id = ?")) {
            statement.setObject(1, LocalDateTime.now());
            statement.setLong(2, sessionId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新会话时间失败：" + e.getMessage(), e);
        }
    }

    public void delete(long sessionId) {
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                H2ActionProposalStore.deleteForSession(connection, sessionId);
                H2ChatTurnStore.deleteForSession(connection, sessionId);
                ChatAttachmentStore.deleteForSession(connection, sessionId);
                try (PreparedStatement statement =
                        connection.prepareStatement(
                                "DELETE FROM chat_tool_traces WHERE session_id = ?")) {
                    statement.setLong(1, sessionId);
                    statement.executeUpdate();
                }
                try (PreparedStatement statement =
                        connection.prepareStatement(
                                "DELETE FROM chat_messages WHERE session_id = ?")) {
                    statement.setLong(1, sessionId);
                    statement.executeUpdate();
                }
                deleteTeamData(connection, sessionId);
                try (PreparedStatement statement =
                        connection.prepareStatement(
                                "DELETE FROM chat_sessions WHERE session_id = ?")) {
                    statement.setLong(1, sessionId);
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("删除会话失败：" + e.getMessage(), e);
        }
    }

    public List<ChatMessage> messages(long sessionId) {
        String sql =
                """
                SELECT message_id, session_id, role, content, tools_json, model, routing_json,
                       citations_json, created_at
                FROM chat_messages WHERE session_id = ? ORDER BY message_id
                """;
        Map<Long, List<ActionProposal>> proposals = proposalsByMessage(sessionId);
        Map<Long, List<ChatAttachmentRef>> attachments =
                new ChatAttachmentStore(database).refsByMessage(sessionId);
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                List<ChatMessage> messages = new ArrayList<>();
                while (rs.next()) {
                    long messageId = rs.getLong("message_id");
                    messages.add(
                            mapMessage(
                                    rs,
                                    proposals.getOrDefault(messageId, List.of()),
                                    attachments.getOrDefault(messageId, List.of())));
                }
                return List.copyOf(messages);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询会话消息失败：" + e.getMessage(), e);
        }
    }

    public Optional<ChatMessage> message(long sessionId, long messageId) {
        String sql =
                """
                SELECT message_id, session_id, role, content, tools_json, model, routing_json,
                       citations_json, created_at
                FROM chat_messages WHERE session_id = ? AND message_id = ?
                """;
        List<ActionProposal> proposals =
                proposalsByMessage(sessionId).getOrDefault(messageId, List.of());
        List<ChatAttachmentRef> attachments =
                new ChatAttachmentStore(database).refs(sessionId, messageId);
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, sessionId);
            statement.setLong(2, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next()
                        ? Optional.of(mapMessage(rs, proposals, attachments))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询会话消息失败：" + e.getMessage(), e);
        }
    }

    /** 一次查询按消息分组，历史回放不产生 N+1。 */
    private Map<Long, List<ActionProposal>> proposalsByMessage(long sessionId) {
        Map<Long, List<ActionProposal>> grouped = new HashMap<>();
        for (ActionProposal proposal : proposalStore.forSession(sessionId)) {
            if (proposal.messageId() <= 0) {
                continue;
            }
            grouped.computeIfAbsent(proposal.messageId(), key -> new ArrayList<>())
                    .add(proposal);
        }
        return grouped;
    }

    /** 会话内用户提问次数，用作向量记录的轮次索引。 */
    public int userTurnCount(long sessionId) {
        String sql = "SELECT COUNT(*) FROM chat_messages WHERE session_id = ? AND role = ?";
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, sessionId);
            statement.setString(2, ROLE_USER);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("统计用户轮次失败：" + e.getMessage(), e);
        }
    }

    public ChatMessage append(
            long sessionId, String role, String content, List<String> tools, String model) {
        LocalDateTime now = LocalDateTime.now();
        long id;
        try (Connection connection = database.connection()) {
            id = insertMessage(connection, sessionId, role, content, tools, model, null, now);
        } catch (SQLException e) {
            throw new IllegalStateException("保存会话消息失败：" + e.getMessage(), e);
        }
        touch(sessionId);
        return new ChatMessage(id, sessionId, role, content, tools, model, now);
    }

    /** 供轮次事务复用的消息写入；不提交、不 touch 会话，由调用方控制事务边界。 */
    static long insertMessage(
            Connection connection,
            long sessionId,
            String role,
            String content,
            List<String> tools,
            String model,
            String turnId,
            LocalDateTime now)
            throws SQLException {
        String sql =
                """
                INSERT INTO chat_messages (session_id, role, content, tools_json, model,
                    turn_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement =
                connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setLong(1, sessionId);
            statement.setString(2, role);
            statement.setString(3, content == null ? "" : content);
            if (tools == null || tools.isEmpty()) {
                statement.setNull(4, java.sql.Types.CLOB);
            } else {
                statement.setString(4, JsonSupport.toJson(tools));
            }
            statement.setString(5, model);
            statement.setString(6, turnId);
            statement.setObject(7, now);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    /**
     * 助手回复与本次回答的工具追溯在同一事务内落库，避免出现“有消息无依据”的半条记录。
     */
    public ChatMessage appendAssistant(
            long sessionId,
            String content,
            List<String> tools,
            String model,
            List<ChatToolTrace> traces) {
        return appendAssistant(sessionId, content, tools, model, traces, null, List.of(), null);
    }

    public ChatMessage appendAssistant(
            long sessionId,
            String content,
            List<String> tools,
            String model,
            List<ChatToolTrace> traces,
            ChatRouting routing,
            List<ActionProposal> proposals) {
        return appendAssistant(sessionId, content, tools, model, traces, routing, proposals, null);
    }

    public ChatMessage appendAssistant(
            long sessionId,
            String content,
            List<String> tools,
            String model,
            List<ChatToolTrace> traces,
            ChatRouting routing,
            List<ActionProposal> proposals,
            String turnId) {
        return appendAssistant(
                sessionId, content, tools, model, traces, routing, proposals, turnId, List.of());
    }

    /**
     * 助手回复、路由快照、待确认提案、引用与工具追溯在同一事务内落库，
     * 避免出现“有卡片无消息”或“有消息无依据”的半条记录。
     *
     * <p>带 turnId 时按唯一索引幂等：重复提交与接管重放只会保留一条助手消息。
     */
    public ChatMessage appendAssistant(
            long sessionId,
            String content,
            List<String> tools,
            String model,
            List<ChatToolTrace> traces,
            ChatRouting routing,
            List<ActionProposal> proposals,
            String turnId,
            List<Citation> citations) {
        String sql =
                """
                INSERT INTO chat_messages (session_id, role, content, tools_json, model,
                    routing_json, turn_id, citations_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        LocalDateTime now = LocalDateTime.now();
        if (turnId != null) {
            Optional<Long> existing = findMessageIdByTurn(turnId);
            if (existing.isPresent()) {
                return new ChatMessage(
                        existing.get(),
                        sessionId,
                        ROLE_ASSISTANT,
                        content,
                        tools,
                        model,
                        routing,
                        proposals,
                        now,
                        citations);
            }
        }
        long id;
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement =
                        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    statement.setLong(1, sessionId);
                    statement.setString(2, ROLE_ASSISTANT);
                    statement.setString(3, content == null ? "" : content);
                    if (tools == null || tools.isEmpty()) {
                        statement.setNull(4, java.sql.Types.CLOB);
                    } else {
                        statement.setString(4, JsonSupport.toJson(tools));
                    }
                    statement.setString(5, model);
                    if (routing == null) {
                        statement.setNull(6, java.sql.Types.CLOB);
                    } else {
                        statement.setString(6, JsonSupport.toJson(routing));
                    }
                    statement.setString(7, turnId);
                    if (citations == null || citations.isEmpty()) {
                        statement.setNull(8, java.sql.Types.CLOB);
                    } else {
                        statement.setString(8, JsonSupport.toJson(citations));
                    }
                    statement.setObject(9, now);
                    statement.executeUpdate();
                    try (ResultSet keys = statement.getGeneratedKeys()) {
                        keys.next();
                        id = keys.getLong(1);
                    }
                }
                if (traces != null) {
                    for (ChatToolTrace trace : traces) {
                        insertTrace(connection, sessionId, id, trace, now);
                    }
                }
                if (proposals != null) {
                    for (ActionProposal proposal : proposals) {
                        H2ActionProposalStore.insert(
                                connection, sessionId, id, proposal, now);
                    }
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            if (turnId != null && isDuplicateKey(e)) {
                Optional<Long> existing = findMessageIdByTurn(turnId);
                if (existing.isPresent()) {
                    return new ChatMessage(
                            existing.get(),
                            sessionId,
                            ROLE_ASSISTANT,
                            content,
                            tools,
                            model,
                            routing,
                            proposals,
                            now,
                            citations);
                }
            }
            throw new IllegalStateException("保存会话消息失败：" + e.getMessage(), e);
        }
        touch(sessionId);
        return new ChatMessage(
                id,
                sessionId,
                ROLE_ASSISTANT,
                content,
                tools,
                model,
                routing,
                proposals,
                now,
                citations);
    }

    /** 按轮次查找已落库的助手消息，用于重复提交与接管重放。 */
    public Optional<Long> findMessageIdByTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT message_id FROM chat_messages WHERE turn_id = ?";
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, turnId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(rs.getLong(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询轮次消息失败：" + e.getMessage(), e);
        }
    }

    private static boolean isDuplicateKey(SQLException e) {
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }

    private static long insertTrace(
            Connection connection,
            long sessionId,
            long messageId,
            ChatToolTrace trace,
            LocalDateTime now)
            throws SQLException {
        String sql =
                """
                INSERT INTO chat_tool_traces (message_id, session_id, tool_call_id, tool_name,
                    agent, run_id, node_id, args_json, result_json, truncated, result_state,
                    duration_ms, employees_json, period, department, amounts_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement =
                connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setLong(1, messageId);
            statement.setLong(2, sessionId);
            statement.setString(3, trace.toolCallId());
            statement.setString(4, trace.toolName());
            statement.setString(5, trace.agent());
            if (trace.runId() > 0) {
                statement.setLong(6, trace.runId());
            } else {
                statement.setNull(6, java.sql.Types.BIGINT);
            }
            statement.setString(7, trace.nodeId());
            statement.setString(8, trace.argsJson());
            statement.setString(9, trace.resultJson());
            statement.setBoolean(10, trace.truncated());
            statement.setString(11, trace.resultState());
            statement.setLong(12, trace.durationMs());
            statement.setString(
                    13,
                    trace.employees().isEmpty()
                            ? null
                            : JsonSupport.toJson(trace.employees()));
            statement.setString(14, trace.period());
            statement.setString(15, trace.department());
            statement.setString(
                    16, trace.amounts().isEmpty() ? null : JsonSupport.toJson(trace.amounts()));
            statement.setObject(17, now);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0L;
            }
        }
    }

    /**
     * 影子运行没有助手消息，追溯以 message_id=0 单独落库，通过 run_id 查询；
     * 不写入主消息，避免污染聊天页的计算依据。
     */
    public List<ChatToolTrace> appendTraces(
            long sessionId, long messageId, List<ChatToolTrace> traces) {
        if (traces == null || traces.isEmpty()) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now();
        List<ChatToolTrace> persisted = new ArrayList<>();
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                for (ChatToolTrace trace : traces) {
                    long id = insertTrace(connection, sessionId, messageId, trace, now);
                    persisted.add(
                            new ChatToolTrace(
                                    id,
                                    messageId,
                                    sessionId,
                                    trace.toolCallId(),
                                    trace.toolName(),
                                    trace.agent(),
                                    trace.runId(),
                                    trace.nodeId(),
                                    trace.argsJson(),
                                    trace.resultJson(),
                                    trace.truncated(),
                                    trace.resultState(),
                                    trace.durationMs(),
                                    trace.employees(),
                                    trace.period(),
                                    trace.department(),
                                    trace.amounts(),
                                    now));
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("保存工具追溯失败：" + e.getMessage(), e);
        }
        return List.copyOf(persisted);
    }

    /** 按运行读取 shadow/回退运行的工具追溯；主消息追溯仍走 {@link #traces(long, long)}。 */
    public List<ChatToolTrace> tracesForRun(long runId) {
        String sql =
                """
                SELECT trace_id, message_id, session_id, tool_call_id, tool_name, agent,
                       run_id, node_id, args_json, result_json, truncated, result_state,
                       duration_ms, employees_json, period, department, amounts_json, created_at
                FROM chat_tool_traces
                WHERE run_id = ?
                ORDER BY trace_id
                """;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, runId);
            try (ResultSet rs = statement.executeQuery()) {
                List<ChatToolTrace> traces = new ArrayList<>();
                while (rs.next()) {
                    traces.add(mapTrace(rs));
                }
                return List.copyOf(traces);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询运行工具追溯失败：" + e.getMessage(), e);
        }
    }

    /** 某条助手消息的计算依据；sessionId 参与过滤，防止跨会话越权读取。 */
    public List<ChatToolTrace> traces(long sessionId, long messageId) {
        String sql =
                """
                SELECT trace_id, message_id, session_id, tool_call_id, tool_name, agent,
                       run_id, node_id, args_json, result_json, truncated, result_state,
                       duration_ms, employees_json, period, department, amounts_json, created_at
                FROM chat_tool_traces
                WHERE session_id = ? AND message_id = ?
                ORDER BY trace_id
                """;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, sessionId);
            statement.setLong(2, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                List<ChatToolTrace> traces = new ArrayList<>();
                while (rs.next()) {
                    traces.add(mapTrace(rs));
                }
                return List.copyOf(traces);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询工具追溯失败：" + e.getMessage(), e);
        }
    }

    @Override
    public String persona(long sessionId) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "SELECT persona_key FROM chat_sessions WHERE session_id = ?")) {
            statement.setLong(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return "";
                }
                String value = rs.getString(1);
                return value == null ? "" : value;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取会话角色失败：" + e.getMessage(), e);
        }
    }

    @Override
    public void savePersona(long sessionId, String persona) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "UPDATE chat_sessions SET persona_key = ?, updated_at = ? WHERE session_id = ?")) {
            statement.setString(1, persona);
            statement.setObject(2, LocalDateTime.now());
            statement.setLong(3, sessionId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存会话角色失败：" + e.getMessage(), e);
        }
    }

    @Override
    public int cancelPendingActions(long sessionId) {
        return proposalStore.cancelPendingForSession(sessionId);
    }

    @Override
    public String agentDefinitionSig(long sessionId) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "SELECT agent_definition_sig FROM chat_sessions WHERE session_id = ?")) {
            statement.setLong(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return "";
                }
                String value = rs.getString(1);
                return value == null ? "" : value;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取会话定义签名失败：" + e.getMessage(), e);
        }
    }

    @Override
    public void saveAgentDefinitionSig(long sessionId, String signature) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "UPDATE chat_sessions SET agent_definition_sig = ? WHERE session_id = ?")) {
            statement.setString(1, signature == null || signature.isBlank() ? null : signature);
            statement.setLong(2, sessionId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存会话定义签名失败：" + e.getMessage(), e);
        }
    }

    /** 会话显式绑定的知识库 ID；空表示未收窄，检索时默认使用当前账号可读的全部已启用库。 */
    @Override
    public List<Long> kbSeriesIds(long sessionId) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "SELECT kb_series_ids FROM chat_sessions WHERE session_id = ?")) {
            statement.setLong(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return List.of();
                }
                String value = rs.getString(1);
                if (value == null || value.isBlank()) {
                    return List.of();
                }
                return JsonSupport.fromJson(value, new TypeReference<List<Long>>() {});
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取会话知识库绑定失败：" + e.getMessage(), e);
        }
    }

    public void saveKbSeriesIds(long sessionId, List<Long> seriesIds) {
        String value =
                seriesIds == null || seriesIds.isEmpty()
                        ? null
                        : JsonSupport.toJson(seriesIds);
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "UPDATE chat_sessions SET kb_series_ids = ?, updated_at = ? WHERE session_id = ?")) {
            statement.setString(1, value);
            statement.setObject(2, LocalDateTime.now());
            statement.setLong(3, sessionId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存会话知识库绑定失败：" + e.getMessage(), e);
        }
    }

    /** 只取最近一条助手消息的引用列，走 (session_id, message_id) 索引。 */
    @Override
    public boolean lastAssistantCited(long sessionId) {
        String sql =
                """
                SELECT citations_json FROM chat_messages
                WHERE session_id = ? AND role = ?
                ORDER BY message_id DESC LIMIT 1
                """;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, sessionId);
            statement.setString(2, ROLE_ASSISTANT);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                String value = rs.getString(1);
                return value != null && !value.isBlank() && !"[]".equals(value.trim());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取上一轮引用失败：" + e.getMessage(), e);
        }
    }

    @Override
    public ChatContextSnapshot loadContext(long sessionId) {
        String sql =
                """
                SELECT context_summary, context_turns, context_through_message_id
                FROM chat_sessions WHERE session_id = ?
                """;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return ChatContextSnapshot.EMPTY;
                }
                String summary = rs.getString(1);
                return new ChatContextSnapshot(
                        summary == null ? "" : summary, rs.getInt(2), rs.getLong(3));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取会话上下文失败：" + e.getMessage(), e);
        }
    }

    @Override
    public void saveContext(long sessionId, ChatContextSnapshot snapshot) {
        String sql =
                """
                UPDATE chat_sessions
                SET context_summary = ?, context_turns = ?, context_through_message_id = ?,
                    updated_at = ?
                WHERE session_id = ?
                """;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, snapshot.summary());
            statement.setInt(2, snapshot.summarizedTurns());
            statement.setLong(3, snapshot.throughMessageId());
            statement.setObject(4, LocalDateTime.now());
            statement.setLong(5, sessionId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存会话上下文失败：" + e.getMessage(), e);
        }
    }

    /** 水位之后的最近 {@code limit} 条消息（升序）：倒序取页后反转，避免全量加载。 */
    @Override
    public List<ChatMessage> messagesRecent(long sessionId, long afterMessageId, int limit) {
        return messagesPage(
                sessionId, "message_id > ?", afterMessageId, Math.max(1, limit));
    }

    /** {@code beforeId} 之前的最近 {@code limit} 条消息（升序），用于上滑翻页。 */
    @Override
    public List<ChatMessage> messagesBefore(long sessionId, long beforeId, int limit) {
        return messagesPage(sessionId, "message_id < ?", beforeId, Math.max(1, limit));
    }

    /** 按条件倒序取一页消息再反转成升序；{@code condition} 只允许消息表内的 id 比较。 */
    private List<ChatMessage> messagesPage(
            long sessionId, String condition, long boundId, int limit) {
        String sql =
                """
                SELECT message_id, session_id, role, content, tools_json, model, routing_json,
                       citations_json, created_at
                FROM chat_messages
                WHERE session_id = ? AND %s
                ORDER BY message_id DESC LIMIT ?
                """
                        .formatted(condition);
        Map<Long, List<ActionProposal>> proposals = proposalsByMessage(sessionId);
        Map<Long, List<ChatAttachmentRef>> attachments =
                new ChatAttachmentStore(database).refsByMessage(sessionId);
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, sessionId);
            statement.setLong(2, boundId);
            statement.setInt(3, limit);
            try (ResultSet rs = statement.executeQuery()) {
                List<ChatMessage> messages = new ArrayList<>();
                while (rs.next()) {
                    long messageId = rs.getLong("message_id");
                    messages.add(
                            mapMessage(
                                    rs,
                                    proposals.getOrDefault(messageId, List.of()),
                                    attachments.getOrDefault(messageId, List.of())));
                }
                Collections.reverse(messages);
                return List.copyOf(messages);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询会话消息失败：" + e.getMessage(), e);
        }
    }

    public void clear(long sessionId) {
        try (Connection connection = database.connection()) {
            H2ActionProposalStore.deleteForSession(connection, sessionId);
            H2ChatTurnStore.deleteForSession(connection, sessionId);
            ChatAttachmentStore.deleteForSession(connection, sessionId);
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            "DELETE FROM chat_tool_traces WHERE session_id = ?")) {
                statement.setLong(1, sessionId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            "DELETE FROM chat_messages WHERE session_id = ?")) {
                statement.setLong(1, sessionId);
                statement.executeUpdate();
            }
            deleteTeamData(connection, sessionId);
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            """
                            UPDATE chat_sessions
                            SET context_summary = NULL, context_turns = 0
                            WHERE session_id = ?
                            """)) {
                statement.setLong(1, sessionId);
                statement.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("清空会话消息失败：" + e.getMessage(), e);
        }
    }

    /** 会话清空/删除时同步清理团队运行、节点记录与反馈，避免孤儿数据。 */
    private static void deleteTeamData(Connection connection, long sessionId) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        """
                        DELETE FROM agent_run_records
                        WHERE run_id IN (SELECT run_id FROM agent_team_runs WHERE session_id = ?)
                        """)) {
            statement.setLong(1, sessionId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "DELETE FROM agent_team_runs WHERE session_id = ?")) {
            statement.setLong(1, sessionId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "DELETE FROM chat_feedback WHERE session_id = ?")) {
            statement.setLong(1, sessionId);
            statement.executeUpdate();
        }
    }

    private record SessionHit(ChatSession session, int matchCount, boolean titleMatched) {}

    private static ChatSession mapSession(ResultSet rs) throws SQLException {
        return new ChatSession(
                rs.getLong("session_id"),
                rs.getLong("user_id"),
                rs.getString("title"),
                rs.getObject("created_at", LocalDateTime.class),
                rs.getObject("updated_at", LocalDateTime.class),
                rs.getInt("message_count"),
                rs.getString("last_message"));
    }

    private static ChatToolTrace mapTrace(ResultSet rs) throws SQLException {
        String employeesJson = rs.getString("employees_json");
        List<String> employees =
                employeesJson == null || employeesJson.isBlank()
                        ? List.of()
                        : JsonSupport.fromJson(
                                employeesJson, new TypeReference<List<String>>() {});
        String amountsJson = rs.getString("amounts_json");
        Map<String, BigDecimal> amounts =
                amountsJson == null || amountsJson.isBlank()
                        ? Map.of()
                        : JsonSupport.fromJson(
                                amountsJson,
                                new TypeReference<Map<String, BigDecimal>>() {});
        return new ChatToolTrace(
                rs.getLong("trace_id"),
                rs.getLong("message_id"),
                rs.getLong("session_id"),
                rs.getString("tool_call_id"),
                rs.getString("tool_name"),
                rs.getString("agent"),
                rs.getLong("run_id"),
                rs.getString("node_id"),
                rs.getString("args_json"),
                rs.getString("result_json"),
                rs.getBoolean("truncated"),
                rs.getString("result_state"),
                rs.getLong("duration_ms"),
                employees,
                rs.getString("period"),
                rs.getString("department"),
                amounts,
                rs.getObject("created_at", LocalDateTime.class));
    }

    private static ChatMessage mapMessage(
            ResultSet rs, List<ActionProposal> proposals, List<ChatAttachmentRef> attachments)
            throws SQLException {
        String toolsJson = rs.getString("tools_json");
        List<String> tools =
                toolsJson == null || toolsJson.isBlank()
                        ? List.of()
                        : Arrays.asList(JsonSupport.fromJson(toolsJson, String[].class));
        return new ChatMessage(
                rs.getLong("message_id"),
                rs.getLong("session_id"),
                rs.getString("role"),
                rs.getString("content"),
                tools,
                rs.getString("model"),
                routingOf(rs.getString("routing_json")),
                proposals,
                rs.getObject("created_at", LocalDateTime.class),
                citationsOf(rs.getString("citations_json")),
                attachments);
    }

    /** 旧消息没有引用列；损坏的引用按无引用处理，避免历史加载整体失败。 */
    private static List<Citation> citationsOf(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return JsonSupport.fromJson(json, new TypeReference<List<Citation>>() {});
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }

    /** 旧消息没有路由列；损坏的快照按未记录处理，避免历史加载整体失败。 */
    private static ChatRouting routingOf(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JsonSupport.fromJson(json, ChatRouting.class);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
