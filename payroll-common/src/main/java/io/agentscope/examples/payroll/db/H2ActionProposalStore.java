package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.ActionProposalMapper;
import io.agentscope.examples.payroll.domain.ActionProposal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 写操作提案的持久化。状态流转全部使用条件 UPDATE（{@code WHERE status = 'PENDING'}），
 * 只有真正更新到的请求才继续执行，因此重复确认与多标签页并发点击天然幂等。
 *
 * <p>{@link #insert} / {@link #deleteForSession} 仍是接收外部连接的静态方法：调用方
 * {@link H2ChatStore} 把它们纳入自己的事务，待 M3 该仓储迁到 Mapper 后一并收回。
 */
public final class H2ActionProposalStore {

    private final ActionProposalMapper mapper;

    public H2ActionProposalStore(ActionProposalMapper mapper) {
        this.mapper = mapper;
    }

    public Optional<ActionProposal> find(String proposalId) {
        return Optional.ofNullable(mapper.find(proposalId));
    }

    /** 会话内全部提案；供历史消息一次性批量恢复卡片，避免逐条查询。 */
    public List<ActionProposal> forSession(long sessionId) {
        expireDue(sessionId);
        return List.copyOf(mapper.listBySession(sessionId));
    }

    /** 助手消息落库时与消息同事务写入提案，避免“有卡片无消息”的半条记录。 */
    static void insert(
            Connection connection,
            long sessionId,
            long messageId,
            ActionProposal proposal,
            LocalDateTime now)
            throws SQLException {
        String sql =
                """
                INSERT INTO chat_action_proposals (proposal_id, user_id, session_id, message_id,
                    agent_path, tool_name, params_json, summary, risk_level, safety_source, status,
                    idempotency_key, snapshot_hash, created_at, expires_at, confirmed_by,
                    confirmed_at, executed_at, result_json, error_message)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, proposal.proposalId());
            statement.setLong(2, proposal.userId());
            statement.setLong(3, sessionId);
            statement.setLong(4, messageId);
            statement.setString(5, proposal.agentPath());
            statement.setString(6, proposal.toolName());
            setClob(statement, 7, proposal.paramsJson());
            statement.setString(8, proposal.summary());
            statement.setString(9, proposal.riskLevel());
            statement.setString(10, proposal.safetySource());
            statement.setString(11, proposal.status());
            statement.setString(12, proposal.idempotencyKey());
            statement.setString(13, proposal.snapshotHash());
            statement.setObject(14, now);
            statement.setObject(15, proposal.expiresAt());
            if (proposal.confirmedBy() > 0) {
                statement.setLong(16, proposal.confirmedBy());
            } else {
                statement.setNull(16, Types.BIGINT);
            }
            statement.setObject(17, proposal.confirmedAt());
            statement.setObject(18, proposal.executedAt());
            setClob(statement, 19, proposal.resultJson());
            statement.setString(20, proposal.errorMessage());
            statement.executeUpdate();
        }
    }

    /** PENDING → CONFIRMED；返回 true 表示本次请求真正赢得了执行权。 */
    public boolean confirmPending(String proposalId, long userId, String idempotencyKey) {
        return mapper.confirmPending(proposalId, userId, idempotencyKey, LocalDateTime.now()) == 1;
    }

    public boolean markExecuted(String proposalId, String resultJson) {
        return mapper.markExecuted(proposalId, blankToNull(resultJson), LocalDateTime.now()) == 1;
    }

    public boolean markFailed(String proposalId, String message) {
        return mapper.markFailed(proposalId, blankToNull(message), LocalDateTime.now()) == 1;
    }

    /** PENDING → CANCELED；已进入 CONFIRMED 的提案不允许再取消。 */
    public boolean cancelPending(String proposalId) {
        return mapper.setPendingStatus(proposalId, ActionProposal.STATUS_CANCELED) == 1;
    }

    public boolean markExpired(String proposalId) {
        return mapper.setPendingStatus(proposalId, ActionProposal.STATUS_EXPIRED) == 1;
    }

    /** 历史恢复前把已到期的 PENDING 落为 EXPIRED，避免卡片停留在可点击状态。 */
    public int expireDue(long sessionId) {
        return mapper.expireDue(sessionId, LocalDateTime.now());
    }

    /** 会话重置或角色切换时批量作废未确认提案，防止上一角色的动作被新角色执行。 */
    public int cancelPendingForSession(long sessionId) {
        return mapper.cancelPendingForSession(sessionId);
    }

    /** 会话删除时的物理清理；与消息、trace、团队数据同一事务。 */
    static void deleteForSession(Connection connection, long sessionId) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "DELETE FROM chat_action_proposals WHERE session_id = ?")) {
            statement.setLong(1, sessionId);
            statement.executeUpdate();
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static void setClob(PreparedStatement statement, int index, String value)
            throws SQLException {
        if (value == null || value.isBlank()) {
            statement.setNull(index, Types.CLOB);
        } else {
            statement.setString(index, value);
        }
    }
}
