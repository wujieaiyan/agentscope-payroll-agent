package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.examples.payroll.db.mapper.ActionProposalMapper;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper;
import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper;
import io.agentscope.examples.payroll.db.mapper.ChatFeedbackMapper;
import io.agentscope.examples.payroll.db.mapper.ChatMapper;
import io.agentscope.examples.payroll.db.mapper.ChatTurnMapper;
import io.agentscope.examples.payroll.db.support.DbMappers;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/**
 * delete/clear 的跨表事务：中途失败必须整体回滚，不能留下「消息删了、轮次还在」的半清理状态。
 *
 * <p>clear 在迁移前没有事务；M3c 起语义明确改为全成全败，本用例锁定该契约。
 */
@Tag("integration")
class ChatDataServiceTransactionTest {

    private static final long USER = 7L;

    private PayrollDatabase database;
    private PayrollMappers mappers;
    private long sessionId;
    private long messageId;
    private String turnId;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("chat-data-service-" + System.nanoTime());
        mappers = PayrollMappers.forDatabase(database);
        ChatMapper chatMapper = mappers.chatMapper();
        ChatMapper.SessionInsert session =
                new ChatMapper.SessionInsert(
                        USER, "事务回滚", LocalDateTime.now(), LocalDateTime.now());
        chatMapper.insertSession(session);
        sessionId = session.sessionId();

        ChatMapper.MessageInsert message =
                new ChatMapper.MessageInsert(
                        sessionId, "USER", "问题", null, null, null, null, null,
                        LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
        chatMapper.insertMessage(message);
        messageId = message.messageId();

        turnId = "turn-" + sessionId;
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        mappers.chatTurnMapper().insertTurn(
                new ChatTurnMapper.TurnInsert(
                        turnId, sessionId, USER, messageId, 0L, "RUNNING", "node-a", 1L, 0L,
                        null, now, now, null, null, null, null));
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("clear 中途失败回滚：消息、轮次与上下文保持原样")
    void clearRollsBackWhenAChildDeleteFails() {
        ChatDataService service = failingService();

        IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> service.clear(sessionId));

        assertTrue(error.getMessage().startsWith("清空会话消息失败："), error.getMessage());
        assertNotNull(mappers.chatMapper().findMessage(sessionId, messageId), "消息被撤销删除");
        assertNotNull(mappers.chatTurnMapper().find(turnId), "轮次被撤销删除");
        assertNotNull(mappers.chatMapper().findSession(sessionId));
        assertEquals(1, mappers.chatMapper().userTurnCount(sessionId));
    }

    @Test
    @DisplayName("delete 中途失败回滚：会话本身与所有子行都保留")
    void deleteRollsBackWhenAChildDeleteFails() {
        ChatDataService service = failingService();

        IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> service.delete(sessionId));

        assertTrue(error.getMessage().startsWith("删除会话失败："), error.getMessage());
        assertNotNull(mappers.chatMapper().findSession(sessionId));
        assertNotNull(mappers.chatMapper().findMessage(sessionId, messageId));
        assertNotNull(mappers.chatTurnMapper().find(turnId));
    }

    private ChatDataService failingService() {
        ChatAttachmentMapper attachmentMapper = mock(ChatAttachmentMapper.class);
        when(attachmentMapper.deleteBySession(anyLong()))
                .thenThrow(new DataIntegrityViolationException("注入失败"));
        ChatDataService raw =
                new ChatDataService(
                        mappers.chatMapper(),
                        mappers.chatTurnMapper(),
                        mock(ActionProposalMapper.class),
                        attachmentMapper,
                        mock(AgentTeamMapper.class),
                        mock(ChatFeedbackMapper.class));
        return DbMappers.transactional(raw, mappers.transactionManager());
    }
}
