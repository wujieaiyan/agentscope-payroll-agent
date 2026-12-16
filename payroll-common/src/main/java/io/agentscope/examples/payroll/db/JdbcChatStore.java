package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.examples.payroll.db.mapper.ChatMapper;
import io.agentscope.examples.payroll.domain.ActionProposal;
import io.agentscope.examples.payroll.domain.ChatAttachmentRef;
import io.agentscope.examples.payroll.domain.ChatContextSnapshot;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 对话窗口与消息的持久化；所有查询都带 user_id，保证跨用户隔离。 */
public class JdbcChatStore implements ChatContextStore {

    public static final String ROLE_USER = "USER";
    public static final String ROLE_ASSISTANT = "ASSISTANT";
    public static final String ROLE_ERROR = "ERROR";

    private static final int SNIPPET_BEFORE = 24;
    private static final int SNIPPET_AFTER = 40;
    private static final int SNIPPET_MAX = 120;

    private final ChatMapper chatMapper;
    private final JdbcActionProposalStore proposalStore;
    private final ChatAttachmentStore attachmentStore;
    private final ChatDataService chatDataService;

    public JdbcChatStore(
            ChatMapper chatMapper,
            JdbcActionProposalStore proposalStore,
            ChatAttachmentStore attachmentStore,
            ChatDataService chatDataService) {
        this.chatMapper = chatMapper;
        this.proposalStore = proposalStore;
        this.attachmentStore = attachmentStore;
        this.chatDataService = chatDataService;
    }

    public ChatSession create(long userId, String title) {
        LocalDateTime now = LocalDateTime.now();
        ChatMapper.SessionInsert insert =
                new ChatMapper.SessionInsert(userId, title, now, now);
        try {
            chatMapper.insertSession(insert);
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建会话失败：" + e.getMessage(), e);
        }
        return find(insert.sessionId()).orElseThrow();
    }

    public List<ChatSession> sessions(long userId) {
        try {
            return chatMapper.sessionsByUser(userId).stream()
                    .map(JdbcChatStore::toSession)
                    .toList();
        } catch (DataAccessException e) {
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
        try {
            for (ChatMapper.SearchRow row : chatMapper.searchSessions(userId, pattern, limit + 1)) {
                String title = row.title();
                ChatSession session =
                        new ChatSession(
                                row.sessionId(),
                                userId,
                                title,
                                row.createdAt(),
                                row.updatedAt(),
                                row.messageCount(),
                                null);
                boolean titleMatched =
                        title != null && title.toLowerCase(Locale.ROOT).contains(lower);
                hits.add(new SessionHit(session, row.matchCount(), titleMatched));
            }
        } catch (DataAccessException e) {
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
        List<Long> ids = hits.stream().map(hit -> hit.session().id()).toList();
        Map<Long, List<ChatSearchMatch>> matches = new HashMap<>();
        try {
            for (ChatMapper.MatchRow row : chatMapper.searchMatches(ids, pattern)) {
                matches.computeIfAbsent(row.sessionId(), key -> new ArrayList<>())
                        .add(
                                new ChatSearchMatch(
                                        row.messageId(),
                                        row.role(),
                                        snippet(row.content(), lower),
                                        row.createdAt()));
            }
        } catch (DataAccessException e) {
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
        try {
            return chatMapper.allSessions().stream().map(JdbcChatStore::toSession).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询全部会话失败：" + e.getMessage(), e);
        }
    }

    public Optional<ChatSession> find(long sessionId) {
        try {
            return Optional.ofNullable(chatMapper.findSession(sessionId))
                    .map(JdbcChatStore::toSession);
        } catch (DataAccessException e) {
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
        try {
            chatMapper.renameSession(sessionId, title, LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("重命名会话失败：" + e.getMessage(), e);
        }
    }

    public void touch(long sessionId) {
        try {
            chatMapper.touchSession(sessionId, LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新会话时间失败：" + e.getMessage(), e);
        }
    }

    /** 跨表删除上移到 {@link ChatDataService}：同一事务内全成全败。 */
    public void delete(long sessionId) {
        chatDataService.delete(sessionId);
    }

    public List<ChatMessage> messages(long sessionId) {
        Map<Long, List<ActionProposal>> proposals = proposalsByMessage(sessionId);
        Map<Long, List<ChatAttachmentRef>> attachments = attachmentStore.refsByMessage(sessionId);
        try {
            List<ChatMessage> messages = new ArrayList<>();
            for (ChatMapper.MessageRow row : chatMapper.messagesBySession(sessionId)) {
                messages.add(
                        toMessage(
                                row,
                                proposals.getOrDefault(row.messageId(), List.of()),
                                attachments.getOrDefault(row.messageId(), List.of())));
            }
            return List.copyOf(messages);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询会话消息失败：" + e.getMessage(), e);
        }
    }

    public Optional<ChatMessage> message(long sessionId, long messageId) {
        List<ActionProposal> proposals =
                proposalsByMessage(sessionId).getOrDefault(messageId, List.of());
        List<ChatAttachmentRef> attachments = attachmentStore.refs(sessionId, messageId);
        try {
            return Optional.ofNullable(chatMapper.findMessage(sessionId, messageId))
                    .map(row -> toMessage(row, proposals, attachments));
        } catch (DataAccessException e) {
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
        try {
            return chatMapper.userTurnCount(sessionId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计用户轮次失败：" + e.getMessage(), e);
        }
    }

    public ChatMessage append(
            long sessionId, String role, String content, List<String> tools, String model) {
        LocalDateTime now = LocalDateTime.now();
        ChatMapper.MessageInsert insert =
                new ChatMapper.MessageInsert(
                        sessionId,
                        role,
                        content == null ? "" : content,
                        toolsJson(tools),
                        model,
                        null,
                        null,
                        null,
                        now);
        try {
            chatMapper.insertMessage(insert);
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存会话消息失败：" + e.getMessage(), e);
        }
        touch(sessionId);
        return new ChatMessage(insert.messageId(), sessionId, role, content, tools, model, now);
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
    @Transactional(isolation = Isolation.READ_COMMITTED)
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
        LocalDateTime now = LocalDateTime.now();
        if (turnId != null) {
            Optional<Long> existing = findMessageIdByTurn(turnId);
            if (existing.isPresent()) {
                return replay(
                        existing.get(),
                        sessionId,
                        content,
                        tools,
                        model,
                        routing,
                        proposals,
                        now,
                        citations);
            }
        }
        ChatMapper.MessageInsert insert =
                new ChatMapper.MessageInsert(
                        sessionId,
                        ROLE_ASSISTANT,
                        content == null ? "" : content,
                        toolsJson(tools),
                        model,
                        routing == null ? null : JsonSupport.toJson(routing),
                        turnId,
                        citations == null || citations.isEmpty()
                                ? null
                                : JsonSupport.toJson(citations),
                        now);
        try {
            chatMapper.insertMessage(insert);
            long id = insert.messageId();
            if (traces != null) {
                for (ChatToolTrace trace : traces) {
                    chatMapper.insertTrace(traceInsert(sessionId, id, trace, now));
                }
            }
            if (proposals != null) {
                for (ActionProposal proposal : proposals) {
                    proposalStore.insert(sessionId, id, proposal, now);
                }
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
        } catch (DataIntegrityViolationException e) {
            if (turnId != null) {
                Optional<Long> existing = findMessageIdByTurn(turnId);
                if (existing.isPresent()) {
                    return replay(
                            existing.get(),
                            sessionId,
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
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存会话消息失败：" + e.getMessage(), e);
        }
    }

    private static ChatMessage replay(
            long id,
            long sessionId,
            String content,
            List<String> tools,
            String model,
            ChatRouting routing,
            List<ActionProposal> proposals,
            LocalDateTime now,
            List<Citation> citations) {
        return new ChatMessage(
                id, sessionId, ROLE_ASSISTANT, content, tools, model, routing, proposals, now,
                citations);
    }

    /** 按轮次查找已落库的助手消息，用于重复提交与接管重放。 */
    public Optional<Long> findMessageIdByTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(chatMapper.findMessageIdByTurn(turnId));
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询轮次消息失败：" + e.getMessage(), e);
        }
    }

    private static ChatMapper.TraceInsert traceInsert(
            long sessionId, long messageId, ChatToolTrace trace, LocalDateTime now) {
        return new ChatMapper.TraceInsert(
                messageId,
                sessionId,
                trace.toolCallId(),
                trace.toolName(),
                trace.agent(),
                trace.runId() > 0 ? trace.runId() : null,
                trace.nodeId(),
                trace.argsJson(),
                trace.resultJson(),
                trace.truncated(),
                trace.resultState(),
                trace.durationMs(),
                trace.employees().isEmpty() ? null : JsonSupport.toJson(trace.employees()),
                trace.period(),
                trace.department(),
                trace.amounts().isEmpty() ? null : JsonSupport.toJson(trace.amounts()),
                now);
    }

    /**
     * 影子运行没有助手消息，追溯以 message_id=0 单独落库，通过 run_id 查询；
     * 不写入主消息，避免污染聊天页的计算依据。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ChatToolTrace> appendTraces(
            long sessionId, long messageId, List<ChatToolTrace> traces) {
        if (traces == null || traces.isEmpty()) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.now();
        List<ChatToolTrace> persisted = new ArrayList<>();
        try {
            for (ChatToolTrace trace : traces) {
                ChatMapper.TraceInsert insert = traceInsert(sessionId, messageId, trace, now);
                chatMapper.insertTrace(insert);
                persisted.add(
                        new ChatToolTrace(
                                insert.traceId(),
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
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存工具追溯失败：" + e.getMessage(), e);
        }
        return List.copyOf(persisted);
    }

    /** 按运行读取 shadow/回退运行的工具追溯；主消息追溯仍走 {@link #traces(long, long)}。 */
    public List<ChatToolTrace> tracesForRun(long runId) {
        try {
            return chatMapper.tracesForRun(runId).stream()
                    .map(JdbcChatStore::toTrace)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询运行工具追溯失败：" + e.getMessage(), e);
        }
    }

    /** 某条助手消息的计算依据；sessionId 参与过滤，防止跨会话越权读取。 */
    public List<ChatToolTrace> traces(long sessionId, long messageId) {
        try {
            return chatMapper.tracesByMessage(sessionId, messageId).stream()
                    .map(JdbcChatStore::toTrace)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询工具追溯失败：" + e.getMessage(), e);
        }
    }

    @Override
    public String persona(long sessionId) {
        try {
            String value = chatMapper.sessionPersona(sessionId);
            return value == null ? "" : value;
        } catch (DataAccessException e) {
            throw new IllegalStateException("读取会话角色失败：" + e.getMessage(), e);
        }
    }

    @Override
    public void savePersona(long sessionId, String persona) {
        try {
            chatMapper.savePersona(sessionId, persona, LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存会话角色失败：" + e.getMessage(), e);
        }
    }

    @Override
    public int cancelPendingActions(long sessionId) {
        return proposalStore.cancelPendingForSession(sessionId);
    }

    @Override
    public String agentDefinitionSig(long sessionId) {
        try {
            String value = chatMapper.sessionAgentDefinitionSig(sessionId);
            return value == null ? "" : value;
        } catch (DataAccessException e) {
            throw new IllegalStateException("读取会话定义签名失败：" + e.getMessage(), e);
        }
    }

    @Override
    public void saveAgentDefinitionSig(long sessionId, String signature) {
        try {
            chatMapper.saveAgentDefinitionSig(
                    sessionId, signature == null || signature.isBlank() ? null : signature);
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存会话定义签名失败：" + e.getMessage(), e);
        }
    }

    /** 会话显式绑定的知识库 ID；空表示未收窄，检索时默认使用当前账号可读的全部已启用库。 */
    @Override
    public List<Long> kbSeriesIds(long sessionId) {
        String value;
        try {
            value = chatMapper.sessionKbSeriesIds(sessionId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("读取会话知识库绑定失败：" + e.getMessage(), e);
        }
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return JsonSupport.fromJson(value, new TypeReference<List<Long>>() {});
    }

    public void saveKbSeriesIds(long sessionId, List<Long> seriesIds) {
        String value =
                seriesIds == null || seriesIds.isEmpty()
                        ? null
                        : JsonSupport.toJson(seriesIds);
        try {
            chatMapper.saveKbSeriesIds(sessionId, value, LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存会话知识库绑定失败：" + e.getMessage(), e);
        }
    }

    /** 只取最近一条助手消息的引用列，走 (session_id, message_id) 索引。 */
    @Override
    public boolean lastAssistantCited(long sessionId) {
        try {
            String value = chatMapper.lastAssistantCitations(sessionId, ROLE_ASSISTANT);
            return value != null && !value.isBlank() && !"[]".equals(value.trim());
        } catch (DataAccessException e) {
            throw new IllegalStateException("读取上一轮引用失败：" + e.getMessage(), e);
        }
    }

    @Override
    public ChatContextSnapshot loadContext(long sessionId) {
        try {
            ChatMapper.ContextRow row = chatMapper.contextRow(sessionId);
            if (row == null) {
                return ChatContextSnapshot.EMPTY;
            }
            return new ChatContextSnapshot(
                    row.contextSummary() == null ? "" : row.contextSummary(),
                    row.contextTurns(),
                    row.contextThroughMessageId() == null ? 0L : row.contextThroughMessageId());
        } catch (DataAccessException e) {
            throw new IllegalStateException("读取会话上下文失败：" + e.getMessage(), e);
        }
    }

    @Override
    public void saveContext(long sessionId, ChatContextSnapshot snapshot) {
        try {
            chatMapper.saveContext(
                    sessionId,
                    snapshot.summary(),
                    snapshot.summarizedTurns(),
                    snapshot.throughMessageId(),
                    LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存会话上下文失败：" + e.getMessage(), e);
        }
    }

    /** 水位之后的最近 {@code limit} 条消息（升序）：倒序取页后反转，避免全量加载。 */
    @Override
    public List<ChatMessage> messagesRecent(long sessionId, long afterMessageId, int limit) {
        try {
            return toAscending(
                    chatMapper.messagesAfter(sessionId, afterMessageId, Math.max(1, limit)));
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询会话消息失败：" + e.getMessage(), e);
        }
    }

    /** {@code beforeId} 之前的最近 {@code limit} 条消息（升序），用于上滑翻页。 */
    @Override
    public List<ChatMessage> messagesBefore(long sessionId, long beforeId, int limit) {
        try {
            return toAscending(
                    chatMapper.messagesBefore(sessionId, beforeId, Math.max(1, limit)));
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询会话消息失败：" + e.getMessage(), e);
        }
    }

    private List<ChatMessage> toAscending(List<ChatMapper.MessageRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        long sessionId = rows.get(0).sessionId();
        Map<Long, List<ActionProposal>> proposals = proposalsByMessage(sessionId);
        Map<Long, List<ChatAttachmentRef>> attachments =
                attachmentStore.refsByMessage(sessionId);
        List<ChatMessage> messages = new ArrayList<>(rows.size());
        for (ChatMapper.MessageRow row : rows) {
            messages.add(
                    toMessage(
                            row,
                            proposals.getOrDefault(row.messageId(), List.of()),
                            attachments.getOrDefault(row.messageId(), List.of())));
        }
        Collections.reverse(messages);
        return List.copyOf(messages);
    }

    /** 跨表清空上移到 {@link ChatDataService}：同一事务内全成全败。 */
    public void clear(long sessionId) {
        chatDataService.clear(sessionId);
    }

    private record SessionHit(ChatSession session, int matchCount, boolean titleMatched) {}

    private static ChatSession toSession(ChatMapper.SessionRow row) {
        return new ChatSession(
                row.sessionId(),
                row.userId(),
                row.title(),
                row.createdAt(),
                row.updatedAt(),
                row.messageCount(),
                row.lastMessage());
    }

    private static ChatToolTrace toTrace(ChatMapper.TraceRow row) {
        List<String> employees =
                row.employeesJson() == null || row.employeesJson().isBlank()
                        ? List.of()
                        : JsonSupport.fromJson(
                                row.employeesJson(), new TypeReference<List<String>>() {});
        Map<String, BigDecimal> amounts =
                row.amountsJson() == null || row.amountsJson().isBlank()
                        ? Map.of()
                        : JsonSupport.fromJson(
                                row.amountsJson(),
                                new TypeReference<Map<String, BigDecimal>>() {});
        return new ChatToolTrace(
                row.traceId(),
                row.messageId(),
                row.sessionId(),
                row.toolCallId(),
                row.toolName(),
                row.agent(),
                row.runId() == null ? 0L : row.runId(),
                row.nodeId(),
                row.argsJson(),
                row.resultJson(),
                row.truncated(),
                row.resultState(),
                row.durationMs(),
                employees,
                row.period(),
                row.department(),
                amounts,
                row.createdAt());
    }

    private static ChatMessage toMessage(
            ChatMapper.MessageRow row,
            List<ActionProposal> proposals,
            List<ChatAttachmentRef> attachments) {
        return new ChatMessage(
                row.messageId(),
                row.sessionId(),
                row.role(),
                row.content(),
                toolsOf(row.toolsJson()),
                row.model(),
                routingOf(row.routingJson()),
                proposals,
                row.createdAt(),
                citationsOf(row.citationsJson()),
                attachments);
    }

    private static String toolsJson(List<String> tools) {
        return tools == null || tools.isEmpty() ? null : JsonSupport.toJson(tools);
    }

    private static List<String> toolsOf(String json) {
        return json == null || json.isBlank()
                ? List.of()
                : Arrays.asList(JsonSupport.fromJson(json, String[].class));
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
