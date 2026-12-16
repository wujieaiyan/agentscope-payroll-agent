package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/**
 * ChatMapper 的边界：自增主键回填、可空列、严格分页边界、全文搜索的角色过滤与每会话截断。
 *
 * <p>写入走 Mapper 自身（与 store 同一套语句），确保用例验证的是生产路径而非另一份 JDBC。
 */
@Tag("integration")
class ChatMapperTest {

    private static final long USER = 7L;

    private PayrollDatabase database;
    private ChatMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("chat-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(ChatMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("无记录时查询返回 null 或空集合")
    void emptyResults() {
        assertNull(mapper.findSession(404L));
        assertTrue(mapper.sessionsByUser(USER).isEmpty());
        assertTrue(mapper.allSessions().isEmpty());
        assertNull(mapper.contextRow(404L));
        assertNull(mapper.findMessageIdByTurn("missing-turn"));
        assertNull(mapper.lastAssistantCitations(404L, "ASSISTANT"));
        assertTrue(mapper.messagesBySession(404L).isEmpty());
        assertEquals(0, mapper.userTurnCount(404L));
        assertNull(mapper.sessionPersona(404L));
        assertNull(mapper.sessionAgentDefinitionSig(404L));
        assertNull(mapper.sessionKbSeriesIds(404L));
    }

    @Test
    @DisplayName("insertSession 回填自增主键，findSession 汇总消息数与最后一条")
    void insertSessionBackfillsKeyAndAggregates() {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long sessionId = newSession(USER, "工资会话", now);
        assertTrue(sessionId > 0);

        long first = insertMessage(sessionId, "USER", "帮我算工资", now, null);
        long second = insertMessage(sessionId, "ASSISTANT", "已核算", now, null);
        assertTrue(second > first);

        ChatMapper.SessionRow row = mapper.findSession(sessionId);
        assertNotNull(row);
        assertEquals(USER, row.userId());
        assertEquals("工资会话", row.title());
        assertEquals(now, row.createdAt());
        assertEquals(now, row.updatedAt());
        assertEquals(2, row.messageCount());
        assertEquals("已核算", row.lastMessage());

        assertEquals(sessionId, mapper.sessionsByUser(USER).get(0).sessionId());
        assertEquals(sessionId, mapper.allSessions().get(0).sessionId());
    }

    @Test
    @DisplayName("messagesAfter/messagesBefore 严格按边界排除自身，倒序取 limit")
    void messagePaginationUsesStrictBoundaries() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long sessionId = newSession(USER, "分页", t);
        long other = newSession(USER, "别的会话", t);
        long m1 = insertMessage(sessionId, "USER", "1", t, null);
        long m2 = insertMessage(sessionId, "ASSISTANT", "2", t, null);
        long m3 = insertMessage(sessionId, "USER", "3", t, null);
        long m4 = insertMessage(sessionId, "ASSISTANT", "4", t, null);
        long m5 = insertMessage(sessionId, "USER", "5", t, null);
        insertMessage(other, "USER", "干扰", t, null);

        assertEquals(
                List.of("5", "4"), contents(mapper.messagesAfter(sessionId, m3, 10)));
        assertTrue(mapper.messagesAfter(sessionId, m5, 10).isEmpty());
        assertTrue(mapper.messagesBefore(sessionId, m1, 10).isEmpty());
        assertEquals(
                List.of("4"), contents(mapper.messagesBefore(sessionId, m5, 1)));
        assertEquals(
                List.of("4", "3", "2", "1"), contents(mapper.messagesBefore(sessionId, m5, 10)));
        assertEquals(5, mapper.messagesBySession(sessionId).size(), "messagesAfter 不泄漏到其它会话");
        assertEquals(
                List.of("1", "2", "3", "4", "5"),
                contents(mapper.messagesBySession(sessionId)));
    }

    @Test
    @DisplayName("可空 JSON 与模型列读回 null，findMessage 按会话限定")
    void nullableColumnsRoundTripAsNull() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long sessionId = newSession(USER, "可空列", t);
        long other = newSession(USER, "另一会话", t);
        long messageId = insertMessage(sessionId, "ASSISTANT", "回答", t, null);

        ChatMapper.MessageRow row = mapper.findMessage(sessionId, messageId);
        assertNotNull(row);
        assertEquals("ASSISTANT", row.role());
        assertEquals("回答", row.content());
        assertEquals(t, row.createdAt());
        assertNull(row.toolsJson());
        assertNull(row.model());
        assertNull(row.routingJson());
        assertNull(row.citationsJson());
        assertNull(mapper.findMessage(other, messageId), "跨会话不可见");
    }

    @Test
    @DisplayName("userTurnCount 只数 USER；lastAssistantCitations 取最新一条；turn_id 反查唯一")
    void userCountsAndTurnLookup() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long sessionId = newSession(USER, "计数", t);
        insertMessage(sessionId, "USER", "q1", t, null);
        long assistant1 = insertMessage(sessionId, "ASSISTANT", "a1", t, "turn-1", "[{\"doc\":1}]");
        insertMessage(sessionId, "USER", "q2", t, null);
        insertMessage(sessionId, "ASSISTANT", "a2", t, "turn-2", "[{\"doc\":2}]");

        assertEquals(2, mapper.userTurnCount(sessionId));
        assertEquals(assistant1, mapper.findMessageIdByTurn("turn-1"));
        assertNull(mapper.findMessageIdByTurn("missing-turn"));
        assertEquals("[{\"doc\":2}]", mapper.lastAssistantCitations(sessionId, "ASSISTANT"));
        assertNull(mapper.lastAssistantCitations(sessionId, "TOOL"));
    }

    @Test
    @DisplayName("searchSessions 命中标题或消息，match_count 只数 USER/ASSISTANT")
    void searchSessionsMatchesTitleOrMessages() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long titled = newSession(USER, "工资核算记录", t);
        long contentHit = newSession(USER, "闲聊", t);
        insertMessage(contentHit, "USER", "帮我核算工资", t, null);
        insertMessage(contentHit, "TOOL", "工资内部日志", t, null);
        long miss = newSession(USER, "天气", t);
        insertMessage(miss, "USER", "今天天气不错", t, null);
        newSession(USER + 1, "工资", t);

        List<ChatMapper.SearchRow> rows = mapper.searchSessions(USER, "%工资%", 10);
        assertEquals(2, rows.size(), "别的用户与未命中的会话都不返回");
        assertEquals(contentHit, rows.get(0).sessionId(), "updated_at、session_id 双降序");
        assertEquals(1, rows.get(0).matchCount(), "TOOL 角色不计入命中数");
        assertEquals(2, rows.get(0).messageCount());
        assertEquals(titled, rows.get(1).sessionId());
        assertEquals(0, rows.get(1).matchCount());
    }

    @Test
    @DisplayName("searchMatches 每会话最多两条且排除非对话角色")
    void searchMatchesTopTwoPerSession() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long first = newSession(USER, "甲", t);
        long second = newSession(USER, "乙", t);
        insertMessage(first, "USER", "工资一", t, null);
        insertMessage(first, "ASSISTANT", "工资二", t, null);
        insertMessage(first, "USER", "工资三", t, null);
        insertMessage(first, "TOOL", "工资四", t, null);
        insertMessage(second, "ASSISTANT", "工资五", t, null);

        List<ChatMapper.MatchRow> matches =
                mapper.searchMatches(List.of(first, second), "%工资%");
        assertEquals(3, matches.size());
        assertEquals(first, matches.get(0).sessionId());
        assertEquals("工资三", matches.get(0).content());
        assertEquals("工资二", matches.get(1).content());
        assertEquals(second, matches.get(2).sessionId());
        assertTrue(matches.stream().noneMatch(row -> "TOOL".equals(row.role())));
    }

    @Test
    @DisplayName("会话元数据与上下文可往返，clear 只清摘要与轮数")
    void sessionMetadataAndContextRoundTrip() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long sessionId = newSession(USER, "元数据", t);

        assertEquals(1, mapper.savePersona(sessionId, "payroll", t));
        assertEquals("payroll", mapper.sessionPersona(sessionId));
        assertEquals(1, mapper.saveAgentDefinitionSig(sessionId, "sig-1"));
        assertEquals("sig-1", mapper.sessionAgentDefinitionSig(sessionId));
        assertEquals(1, mapper.saveKbSeriesIds(sessionId, "[1,2]", t));
        assertEquals("[1,2]", mapper.sessionKbSeriesIds(sessionId));

        long through = insertMessage(sessionId, "USER", "q", t, null);
        assertEquals(1, mapper.saveContext(sessionId, "摘要内容", 3, through, t));
        ChatMapper.ContextRow context = mapper.contextRow(sessionId);
        assertEquals("摘要内容", context.contextSummary());
        assertEquals(3, context.contextTurns());
        assertEquals(through, context.contextThroughMessageId());

        assertEquals(1, mapper.clearSessionContext(sessionId));
        context = mapper.contextRow(sessionId);
        assertNull(context.contextSummary());
        assertEquals(0, context.contextTurns());
        assertEquals(through, context.contextThroughMessageId(), "清空不回收消息边界");
    }

    @Test
    @DisplayName("追溯插入回填主键，按消息与 run 正序查询")
    void traceInsertAndQueries() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long sessionId = newSession(USER, "追溯", t);
        long messageId = insertMessage(sessionId, "ASSISTANT", "回答", t, null);

        long firstTrace = insertTrace(messageId, sessionId, "payroll_update", 900L, "node-a", t);
        long secondTrace = insertTrace(messageId, sessionId, "kb_search", null, null, t);
        assertTrue(secondTrace > firstTrace);
        long otherMessage = insertMessage(sessionId, "ASSISTANT", "另一条", t, null);
        insertTrace(otherMessage, sessionId, "kb_search", 901L, "node-b", t);

        List<ChatMapper.TraceRow> traces = mapper.tracesByMessage(sessionId, messageId);
        assertEquals(2, traces.size());
        assertEquals(firstTrace, traces.get(0).traceId());
        assertEquals("payroll_update", traces.get(0).toolName());
        assertEquals(900L, traces.get(0).runId());
        assertEquals("node-a", traces.get(0).nodeId());
        assertFalse(traces.get(0).truncated());
        assertNull(traces.get(1).runId());
        assertNull(traces.get(1).nodeId());
        assertNull(traces.get(1).resultJson());

        List<ChatMapper.TraceRow> byRun = mapper.tracesForRun(900L);
        assertEquals(1, byRun.size());
        assertEquals(firstTrace, byRun.get(0).traceId());
        assertTrue(mapper.tracesForRun(999L).isEmpty());
    }

    @Test
    @DisplayName("删除语句按会话与单条消息精确清理")
    void deletesScopeCorrectly() {
        LocalDateTime t = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        long sessionId = newSession(USER, "删除", t);
        long other = newSession(USER, "保留", t);
        long keep = insertMessage(sessionId, "USER", "保留", t, null);
        long doomed = insertMessage(sessionId, "ASSISTANT", "删除", t, null);
        insertTrace(doomed, sessionId, "kb_search", null, null, t);
        insertMessage(other, "USER", "别的会话", t, null);

        assertEquals(1, mapper.deleteMessageById(doomed));
        assertEquals(0, mapper.deleteMessageById(doomed));
        assertNotNull(mapper.findMessage(sessionId, keep), "deleteMessageById 只删指定一条");
        assertEquals(1, mapper.deleteTracesBySession(sessionId));
        assertEquals(1, mapper.deleteMessagesBySession(sessionId));
        assertNull(mapper.findMessage(sessionId, keep));
        assertEquals(1, mapper.deleteSession(sessionId));
        assertNull(mapper.findSession(sessionId));
        assertNotNull(mapper.findSession(other));
    }

    private long newSession(long userId, String title, LocalDateTime now) {
        ChatMapper.SessionInsert row = new ChatMapper.SessionInsert(userId, title, now, now);
        mapper.insertSession(row);
        return row.sessionId();
    }

    private long insertMessage(
            long sessionId, String role, String content, LocalDateTime createdAt, String turnId) {
        return insertMessage(sessionId, role, content, createdAt, turnId, null);
    }

    private long insertMessage(
            long sessionId,
            String role,
            String content,
            LocalDateTime createdAt,
            String turnId,
            String citationsJson) {
        ChatMapper.MessageInsert row =
                new ChatMapper.MessageInsert(
                        sessionId, role, content, null, null, null, turnId, citationsJson,
                        createdAt);
        mapper.insertMessage(row);
        return row.messageId();
    }

    private long insertTrace(
            long messageId,
            long sessionId,
            String toolName,
            Long runId,
            String nodeId,
            LocalDateTime createdAt) {
        ChatMapper.TraceInsert row =
                new ChatMapper.TraceInsert(
                        messageId, sessionId, null, toolName, null, runId, nodeId, null, null,
                        false, null, 12L, null, null, null, null, createdAt);
        mapper.insertTrace(row);
        return row.traceId();
    }

    private static List<String> contents(List<ChatMapper.MessageRow> rows) {
        return rows.stream().map(ChatMapper.MessageRow::content).toList();
    }
}
