package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.ActionProposalMapper;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper;
import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper;
import io.agentscope.examples.payroll.db.mapper.ChatFeedbackMapper;
import io.agentscope.examples.payroll.db.mapper.ChatMapper;
import io.agentscope.examples.payroll.db.mapper.ChatTurnMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 跨表删除/清空：会话、消息、追溯、附件、提案、轮次、团队数据必须在同一事务内完成，
 * 任一步失败整体回滚，避免「消息删了、轮次还在」的半清理状态。
 *
 * <p>放在 {@code db} 包而不是 {@code service}：它直接持有 Mapper，
 * 需要留在允许依赖 Mapper 的边界内（见 ArchUnit 规则）。
 */
public class ChatDataService {

    private final ChatMapper chatMapper;
    private final ChatTurnMapper turnMapper;
    private final ActionProposalMapper proposalMapper;
    private final ChatAttachmentMapper attachmentMapper;
    private final AgentTeamMapper teamMapper;
    private final ChatFeedbackMapper feedbackMapper;

    public ChatDataService(
            ChatMapper chatMapper,
            ChatTurnMapper turnMapper,
            ActionProposalMapper proposalMapper,
            ChatAttachmentMapper attachmentMapper,
            AgentTeamMapper teamMapper,
            ChatFeedbackMapper feedbackMapper) {
        this.chatMapper = chatMapper;
        this.turnMapper = turnMapper;
        this.proposalMapper = proposalMapper;
        this.attachmentMapper = attachmentMapper;
        this.teamMapper = teamMapper;
        this.feedbackMapper = feedbackMapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(long sessionId) {
        try {
            deleteChildren(sessionId);
            chatMapper.deleteSession(sessionId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除会话失败：" + e.getMessage(), e);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void clear(long sessionId) {
        try {
            deleteChildren(sessionId);
            chatMapper.clearSessionContext(sessionId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清空会话消息失败：" + e.getMessage(), e);
        }
    }

    /** 先删引用方再删被引用方，保证外键顺序与唯一索引清理顺序稳定。 */
    private void deleteChildren(long sessionId) {
        proposalMapper.deleteBySession(sessionId);
        turnMapper.deleteBySession(sessionId);
        attachmentMapper.deleteBySession(sessionId);
        chatMapper.deleteTracesBySession(sessionId);
        chatMapper.deleteMessagesBySession(sessionId);
        teamMapper.deleteRecordsBySession(sessionId);
        teamMapper.deleteRunsBySession(sessionId);
        feedbackMapper.deleteBySession(sessionId);
    }
}
