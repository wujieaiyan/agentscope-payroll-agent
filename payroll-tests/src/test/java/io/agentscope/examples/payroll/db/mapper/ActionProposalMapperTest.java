package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.ActionProposal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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
 * ActionProposalMapper 的边界：空结果、可空列、时间精度与条件 UPDATE 的幂等语义。
 *
 * <p>M3c 起 insert 由 Mapper 提供（在 JdbcChatStore 的助手消息事务内调用），这里仍用裸 JDBC
 * 播种，以便独立控制可空列与时间列。
 */
@Tag("integration")
class ActionProposalMapperTest {

    private static final long USER = 42L;

    private PayrollDatabase database;
    private ActionProposalMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("action-proposal-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(ActionProposalMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("无记录时 find 返回 null，listBySession 返回空集合")
    void emptyResults() {
        assertNull(mapper.find("missing"));
        assertTrue(mapper.listBySession(1L).isEmpty());
    }

    @Test
    @DisplayName("可空列读回空串、confirmed_by 读回 0，时间列按秒往返（MySQL TIMESTAMP 默认精度）")
    void readMappingHandlesNullableColumns() throws SQLException {
        LocalDateTime createdAt = LocalDateTime.now().minusHours(1).truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(30).truncatedTo(ChronoUnit.SECONDS);
        seed("p-1", 7L, ActionProposal.STATUS_PENDING, createdAt, expiresAt);

        ActionProposal proposal = mapper.find("p-1");
        assertNotNull(proposal);
        assertEquals(USER, proposal.userId());
        assertEquals(7L, proposal.sessionId());
        assertEquals(0L, proposal.messageId());
        assertEquals("", proposal.agentPath());
        assertEquals("payroll_update", proposal.toolName());
        assertEquals("", proposal.paramsJson());
        assertEquals("NORMAL", proposal.riskLevel());
        assertEquals("", proposal.safetySource());
        assertEquals(ActionProposal.STATUS_PENDING, proposal.status());
        assertNull(proposal.idempotencyKey());
        assertNull(proposal.snapshotHash());
        assertEquals(createdAt, proposal.createdAt());
        assertEquals(expiresAt, proposal.expiresAt());
        assertEquals(0L, proposal.confirmedBy());
        assertNull(proposal.confirmedAt());
        assertNull(proposal.executedAt());
        assertNull(proposal.resultJson());
        assertNull(proposal.errorMessage());
    }

    @Test
    @DisplayName("confirmPending 只有第一次从 PENDING 改写成功")
    void confirmPendingIsIdempotent() throws SQLException {
        LocalDateTime createdAt = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        seed("p-2", 8L, ActionProposal.STATUS_PENDING, createdAt, null);
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);

        assertEquals(1, mapper.confirmPending("p-2", USER, "idem-2", now));
        assertEquals(0, mapper.confirmPending("p-2", USER, "idem-2", now));
        assertEquals(0, mapper.confirmPending("missing", USER, "idem-x", now));

        ActionProposal proposal = mapper.find("p-2");
        assertEquals(ActionProposal.STATUS_CONFIRMED, proposal.status());
        assertEquals(USER, proposal.confirmedBy());
        assertEquals(now, proposal.confirmedAt());
        assertEquals("idem-2", proposal.idempotencyKey());
    }

    @Test
    @DisplayName("markExecuted 只接受 CONFIRMED，成功后清空 error_message")
    void markExecutedOnlyFromConfirmed() throws SQLException {
        seed("p-3", 9L, ActionProposal.STATUS_PENDING, LocalDateTime.now(), null);
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);

        assertEquals(0, mapper.markExecuted("p-3", "{\"ok\":true}", now), "PENDING 不可直接执行");
        mapper.confirmPending("p-3", USER, "idem-3", now);
        assertEquals(1, mapper.markExecuted("p-3", "{\"ok\":true}", now));
        assertEquals(0, mapper.markExecuted("p-3", "{\"ok\":true}", now));

        ActionProposal proposal = mapper.find("p-3");
        assertEquals(ActionProposal.STATUS_EXECUTED, proposal.status());
        assertEquals("{\"ok\":true}", proposal.resultJson());
        assertNull(proposal.errorMessage());
        assertEquals(now, proposal.executedAt());
    }

    @Test
    @DisplayName("markFailed 只接受 CONFIRMED，失败时清空 result_json")
    void markFailedOnlyFromConfirmed() throws SQLException {
        seed("p-4", 10L, ActionProposal.STATUS_PENDING, LocalDateTime.now(), null);
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);

        assertEquals(0, mapper.markFailed("p-4", "boom", now));
        mapper.confirmPending("p-4", USER, "idem-4", now);
        assertEquals(1, mapper.markFailed("p-4", "boom", now));

        ActionProposal proposal = mapper.find("p-4");
        assertEquals(ActionProposal.STATUS_FAILED, proposal.status());
        assertEquals("boom", proposal.errorMessage());
        assertNull(proposal.resultJson());
    }

    @Test
    @DisplayName("setPendingStatus 只能改写 PENDING 一次")
    void setPendingStatusOnlyOnce() throws SQLException {
        seed("p-5", 11L, ActionProposal.STATUS_PENDING, LocalDateTime.now(), null);

        assertEquals(1, mapper.setPendingStatus("p-5", ActionProposal.STATUS_CANCELED));
        assertEquals(0, mapper.setPendingStatus("p-5", ActionProposal.STATUS_EXPIRED));
        assertEquals(ActionProposal.STATUS_CANCELED, mapper.find("p-5").status());
    }

    @Test
    @DisplayName("expireDue 只作用于本会话已到期且仍 PENDING 的提案")
    void expireDueScopesToSessionAndDuePending() throws SQLException {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        seed("due", 12L, ActionProposal.STATUS_PENDING, now.minusMinutes(10), now.minusMinutes(1));
        seed("future", 12L, ActionProposal.STATUS_PENDING, now, now.plusMinutes(5));
        seed("no-expiry", 12L, ActionProposal.STATUS_PENDING, now, null);
        seed("confirmed", 12L, ActionProposal.STATUS_CONFIRMED, now.minusMinutes(10),
                now.minusMinutes(1));
        seed("other-session", 13L, ActionProposal.STATUS_PENDING, now.minusMinutes(10),
                now.minusMinutes(1));

        assertEquals(1, mapper.expireDue(12L, now));
        assertEquals(ActionProposal.STATUS_EXPIRED, mapper.find("due").status());
        assertEquals(ActionProposal.STATUS_PENDING, mapper.find("future").status());
        assertEquals(ActionProposal.STATUS_PENDING, mapper.find("no-expiry").status());
        assertEquals(ActionProposal.STATUS_CONFIRMED, mapper.find("confirmed").status());
        assertEquals(ActionProposal.STATUS_PENDING, mapper.find("other-session").status());
    }

    @Test
    @DisplayName("listBySession 按 created_at、proposal_id 升序")
    void listBySessionOrdersByCreatedAtThenId() throws SQLException {
        LocalDateTime base = LocalDateTime.now().minusHours(2).truncatedTo(ChronoUnit.SECONDS);
        seed("b", 14L, ActionProposal.STATUS_PENDING, base, null);
        seed("a", 14L, ActionProposal.STATUS_PENDING, base, null);
        seed("late", 14L, ActionProposal.STATUS_PENDING, base.plusMinutes(1), null);
        seed("other", 15L, ActionProposal.STATUS_PENDING, base, null);

        List<ActionProposal> proposals = mapper.listBySession(14L);
        assertEquals(3, proposals.size());
        assertEquals("a", proposals.get(0).proposalId());
        assertEquals("b", proposals.get(1).proposalId());
        assertEquals("late", proposals.get(2).proposalId());
    }

    @Test
    @DisplayName("cancelPendingForSession 只作废本会话的 PENDING")
    void cancelPendingForSessionOnlyPending() throws SQLException {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        seed("p-a", 16L, ActionProposal.STATUS_PENDING, now, null);
        seed("p-b", 16L, ActionProposal.STATUS_PENDING, now, null);
        seed("p-c", 16L, ActionProposal.STATUS_CONFIRMED, now, null);
        seed("p-d", 17L, ActionProposal.STATUS_PENDING, now, null);

        assertEquals(2, mapper.cancelPendingForSession(16L));
        assertEquals(ActionProposal.STATUS_CANCELED, mapper.find("p-a").status());
        assertEquals(ActionProposal.STATUS_CANCELED, mapper.find("p-b").status());
        assertEquals(ActionProposal.STATUS_CONFIRMED, mapper.find("p-c").status());
        assertEquals(ActionProposal.STATUS_PENDING, mapper.find("p-d").status());
    }

    private void seed(
            String proposalId, long sessionId, String status, LocalDateTime createdAt,
            LocalDateTime expiresAt)
            throws SQLException {
        String sql =
                """
                INSERT INTO chat_action_proposals
                    (proposal_id, user_id, session_id, tool_name, summary, status, created_at,
                     expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection connection = database.dataSource().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, proposalId);
            statement.setLong(2, USER);
            statement.setLong(3, sessionId);
            statement.setString(4, "payroll_update");
            statement.setString(5, "更新员工工资");
            statement.setString(6, status);
            statement.setObject(7, createdAt);
            statement.setObject(8, expiresAt);
            statement.executeUpdate();
        }
    }
}
