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
}
