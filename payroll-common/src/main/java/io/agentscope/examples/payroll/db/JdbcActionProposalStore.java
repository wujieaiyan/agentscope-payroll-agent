package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.ActionProposalMapper;
import io.agentscope.examples.payroll.db.mapper.ActionProposalMapper.ProposalInsert;
import io.agentscope.examples.payroll.domain.ActionProposal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 写操作提案的持久化。状态流转全部使用条件 UPDATE（{@code WHERE status = 'PENDING'}），
 * 只有真正更新到的请求才继续执行，因此重复确认与多标签页并发点击天然幂等。
 *
 * <p>{@link #insert} 在助手消息落库的同一事务内调用，由 {@code JdbcChatStore} 提供事务边界。
 */
public final class JdbcActionProposalStore {

    private final ActionProposalMapper mapper;

    public JdbcActionProposalStore(ActionProposalMapper mapper) {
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
    public void insert(
            long sessionId, long messageId, ActionProposal proposal, LocalDateTime now) {
        mapper.insert(
                new ProposalInsert(
                        proposal.proposalId(),
                        proposal.userId(),
                        sessionId,
                        messageId,
                        proposal.agentPath(),
                        proposal.toolName(),
                        proposal.paramsJson(),
                        proposal.summary(),
                        proposal.riskLevel(),
                        proposal.safetySource(),
                        proposal.status(),
                        proposal.idempotencyKey(),
                        proposal.snapshotHash(),
                        now,
                        proposal.expiresAt(),
                        proposal.confirmedBy(),
                        proposal.confirmedAt(),
                        proposal.executedAt(),
                        proposal.resultJson(),
                        proposal.errorMessage()));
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

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
