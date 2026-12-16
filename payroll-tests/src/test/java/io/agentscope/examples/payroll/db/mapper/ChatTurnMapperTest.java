package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * ChatTurnMapper 的边界：可空列、围栏守卫、幂等键反查、失联/超时清扫与围栏计数器。
 */
@Tag("integration")
class ChatTurnMapperTest {

    private static final String RUNNING = "RUNNING";
    private static final String COMPLETED = "COMPLETED";
    private static final String EXPIRED = "EXPIRED";

    private PayrollDatabase database;
    private ChatTurnMapper mapper;
    private ChatMapper chatMapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("chat-turn-mapper-" + System.nanoTime());
        PayrollMappers mappers = PayrollMappers.forDatabase(database);
        mapper = mappers.mapper(ChatTurnMapper.class);
        chatMapper = mappers.mapper(ChatMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("无记录时查询返回 null 或空集合，围栏计数为 0")
    void emptyResults() {
        assertNull(mapper.find("missing-turn"));
        assertNull(mapper.findRunning(404L));
        assertNull(mapper.findByRequestId(404L, "req-x"));
        assertTrue(mapper.recent(404L, 10).isEmpty());
        assertTrue(mapper.findStaleRunning(LocalDateTime.now(), 10).isEmpty());
        assertEquals(0L, mapper.maxFencing(404L));
        assertNull(mapper.readFencing(404L));
    }

    @Test
    @DisplayName("插入后可按键、请求键与 RUNNING 查询，可空列读回 null")
    void insertAndFindRoundTrip() {
        LocalDateTime start = LocalDateTime.now().minusMinutes(5).truncatedTo(ChronoUnit.SECONDS);
        insertTurn("turn-1", 11L, RUNNING, 3L, start, "req-1", 100L);
        insertTurn("turn-2", 11L, COMPLETED, 4L, start.plusMinutes(1), null, 200L);
        insertTurn("turn-3", 12L, RUNNING, 1L, start, "req-3", 300L);

        ChatTurnMapper.TurnRow row = mapper.find("turn-1");
        assertNotNull(row);
        assertEquals(11L, row.sessionId());
        assertEquals(7L, row.userId());
        assertEquals(100L, row.userMessageId());
        assertEquals(0L, row.assistantMessageId());
        assertEquals(RUNNING, row.status());
        assertEquals("node-a", row.ownerNode());
        assertEquals(3L, row.fencingToken());
        assertEquals(0L, row.lastSeq());
        assertEquals(start, row.startedAt());
        assertEquals(start, row.updatedAt());
        assertNull(row.heartbeatAt());
        assertNull(row.deadlineAt());
        assertNull(row.errorMessage());
        assertNull(row.finishedAt());

        assertEquals("turn-1", mapper.findByRequestId(11L, "req-1").turnId());
        assertNull(mapper.findByRequestId(12L, "req-1"), "请求键按会话隔离");
        assertEquals("turn-3", mapper.findRunning(12L).turnId());
        assertEquals("turn-1", mapper.findRunning(11L).turnId(), "只取最新 RUNNING");
    }

    @Test
    @DisplayName("recent 按开始时间倒序并截断")
    void recentOrdersByStartDescending() {
        LocalDateTime base = LocalDateTime.now().minusHours(1).truncatedTo(ChronoUnit.SECONDS);
        insertTurn("old", 21L, COMPLETED, 1L, base, null, 1L);
        insertTurn("mid", 21L, COMPLETED, 2L, base.plusMinutes(10), null, 2L);
        insertTurn("new", 21L, RUNNING, 3L, base.plusMinutes(20), null, 3L);
        insertTurn("other", 22L, RUNNING, 1L, base, null, 4L);

        assertEquals(
                List.of("new", "mid"), mapper.recent(21L, 2).stream()
                        .map(ChatTurnMapper.TurnRow::turnId)
                        .toList());
        assertEquals(
                List.of("new", "mid", "old"), mapper.recent(21L, 10).stream()
                        .map(ChatTurnMapper.TurnRow::turnId)
                        .toList());
    }

    @Test
    @DisplayName("围栏计数器缺失时自增不生效，插入后按 max(floor+1, token+1) 单调推进")
    void fencingCounterIsMonotonic() {
        assertEquals(0, mapper.incrementFencing(31L, 5L), "无计数器行时 UPDATE 不命中");

        assertEquals(1, mapper.insertFencing(31L, 5L));
        assertEquals(5L, mapper.readFencing(31L));
        assertEquals(1, mapper.incrementFencing(31L, 5L));
        assertEquals(6L, mapper.readFencing(31L));
        assertEquals(1, mapper.incrementFencing(31L, 10L));
        assertEquals(11L, mapper.readFencing(31L), "token < floor 时跳到 floor+1");

        insertTurn("t-high", 31L, COMPLETED, 42L, LocalDateTime.now(), null, 1L);
        assertEquals(42L, mapper.maxFencing(31L));
    }

    @Test
    @DisplayName("updateLastSeq 只接受 RUNNING 且围栏匹配的轮次")
    void updateLastSeqGuardsStatusAndFencing() {
        LocalDateTime start = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        insertTurn("seq-turn", 41L, RUNNING, 2L, start, null, 1L);
        LocalDateTime now = start.plusSeconds(5);

        assertEquals(0, mapper.updateLastSeq("seq-turn", 1L, 9L, now), "围栏不匹配");
        assertEquals(1, mapper.updateLastSeq("seq-turn", 2L, 9L, now));
        ChatTurnMapper.TurnRow row = mapper.find("seq-turn");
        assertEquals(9L, row.lastSeq());
        assertEquals(now, row.updatedAt());
        assertNull(row.finishedAt());

        insertTurn("done-turn", 41L, COMPLETED, 2L, start, null, 1L);
        assertEquals(0, mapper.updateLastSeq("done-turn", 2L, 9L, now), "终态不再接受序号");
    }

    @Test
    @DisplayName("finish 与 heartbeat 只作用于围栏匹配的 RUNNING 轮次")
    void finishAndHeartbeatGuardRunningState() {
        LocalDateTime start = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        insertTurn("run-turn", 51L, RUNNING, 3L, start, null, 1L);
        LocalDateTime now = start.plusSeconds(10);

        assertEquals(0, mapper.heartbeat("run-turn", 2L, now), "围栏不匹配");
        assertEquals(1, mapper.heartbeat("run-turn", 3L, now));
        assertEquals(now, mapper.find("run-turn").heartbeatAt());

        assertEquals(0, mapper.finish("run-turn", 2L, COMPLETED, 77L, null, now));
        assertEquals(1, mapper.finish("run-turn", 3L, COMPLETED, 77L, null, now));
        ChatTurnMapper.TurnRow row = mapper.find("run-turn");
        assertEquals(COMPLETED, row.status());
        assertEquals(77L, row.assistantMessageId());
        assertEquals(now, row.finishedAt());
        assertEquals(0, mapper.heartbeat("run-turn", 3L, now.plusSeconds(1)), "终态不再心跳");
    }

    @Test
    @DisplayName("失联扫描回退到 updated_at，孤儿/失联/超时三路清扫互不干扰")
    void sweepsExpireOnlyMatchingTurns() {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime stale = now.minusHours(2);
        long staleMessage = insertMessage(61L);
        long overdueMessage = insertMessage(61L);
        long healthyMessage = insertMessage(61L);
        insertTurn("orphan", 61L, RUNNING, 1L, stale.minusMinutes(1), null, 0L);
        insertTurn("stale", 61L, RUNNING, 2L, stale, null, staleMessage);
        insertTurn("overdue", 61L, RUNNING, 3L, now, null, overdueMessage);
        insertTurn("healthy", 61L, RUNNING, 4L, now, null, healthyMessage);
        mapper.heartbeat("overdue", 3L, now);
        mapper.heartbeat("healthy", 4L, now);
        setDeadline("overdue", now.minusMinutes(1));
        setDeadline("healthy", now.plusMinutes(10));

        List<String> staleIds =
                mapper.findStaleRunning(now.minusHours(1), 10).stream()
                        .map(ChatTurnMapper.TurnRow::turnId)
                        .toList();
        assertEquals(List.of("orphan", "stale"), staleIds, "心跳为空时按 updated_at 判定");

        assertEquals(1, mapper.expireOrphanedRunning("orphan", now));
        assertEquals(EXPIRED, mapper.find("orphan").status());
        assertEquals(1, mapper.expireStale("stale", now, now.minusHours(1)));
        assertEquals(RUNNING, mapper.find("overdue").status(), "失联清扫不伤及心跳健康者");
        assertEquals(1, mapper.expireOverdueRunning("overdue", now));
        assertEquals(EXPIRED, mapper.find("overdue").status());
        assertEquals("overdue", mapper.find("overdue").errorMessage());
        assertEquals(RUNNING, mapper.find("healthy").status());

        assertEquals(4, mapper.deleteBySession(61L), "会话内轮次整体清空");
        assertNull(mapper.find("healthy"));
    }

    @Test
    @DisplayName("cleanup 按开始时间删除历史轮次")
    void cleanupDeletesByStartedAt() {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        insertTurn("old", 71L, COMPLETED, 1L, now.minusHours(3), null, 1L);
        insertTurn("fresh", 71L, COMPLETED, 2L, now, null, 1L);

        assertEquals(1, mapper.cleanup(now.minusHours(1)));
        assertNull(mapper.find("old"));
        assertNotNull(mapper.find("fresh"));
    }

    private void insertTurn(
            String turnId,
            long sessionId,
            String status,
            long fencingToken,
            LocalDateTime start,
            String clientRequestId,
            long userMessageId) {
        mapper.insertTurn(
                new ChatTurnMapper.TurnInsert(
                        turnId, sessionId, 7L, userMessageId, 0L, status, "node-a",
                        fencingToken, 0L, null, start, start, null, null, null,
                        clientRequestId));
    }

    private long insertMessage(long sessionId) {
        ChatMapper.MessageInsert row =
                new ChatMapper.MessageInsert(
                        sessionId, "USER", "问题", null, null, null, null, null,
                        LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
        chatMapper.insertMessage(row);
        return row.messageId();
    }

    private void setDeadline(String turnId, LocalDateTime deadline) {
        // deadline_at 只由 V6 回填，Mapper 无写入口；这里直接用同库连接更新以构造超时场景。
        try (var connection = database.dataSource().getConnection();
                var statement =
                        connection.prepareStatement(
                                "UPDATE chat_turns SET deadline_at = ? WHERE turn_id = ?")) {
            statement.setObject(1, deadline);
            statement.setString(2, turnId);
            statement.executeUpdate();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
