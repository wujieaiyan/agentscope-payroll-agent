package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.JdbcChatStore;
import io.agentscope.examples.payroll.db.JdbcChatTurnStore;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.ChatTurn;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

@Tag("integration")
class ChatTurnRetentionTest {

    private static final long USER_ID = 7L;

    private JdbcChatStore chatStore;
    private JdbcChatTurnStore turnStore;
    private long sessionId;

    @BeforeEach
    void setUp() {
        PayrollDatabase database =
                MySqlTestDatabase.openDatabase("chat-turn-retention-" + System.nanoTime());
        PayrollMappers mappers = PayrollMappers.forDatabase(database);
        chatStore = mappers.chatStore();
        turnStore = mappers.chatTurnStore();
        sessionId = chatStore.create(USER_ID, "保留期会话").id();
    }

    @Test
    @DisplayName("超过保留天数的轮次被删除，未过期的保留")
    void deletesOnlyExpiredTurns() {
        String oldTurn = createTurn("turn-old", 100);
        String recentTurn = createTurn("turn-recent", 1);

        ChatSessionManager manager = manager(90, 0);

        assertEquals(1, manager.cleanupExpiredTurns());
        assertTrue(turnStore.find(oldTurn).isEmpty());
        assertTrue(turnStore.find(recentTurn).isPresent());
    }

    @Test
    @DisplayName("保留天数为 0 时不清理")
    void disabledRetentionKeepsEverything() {
        String oldTurn = createTurn("turn-old", 100);

        assertEquals(0, manager(0, 0).cleanupExpiredTurns());
        assertTrue(turnStore.find(oldTurn).isPresent());
    }

    private ChatSessionManager manager(int retentionDays, int cleanupIntervalMinutes) {
        return ChatSessionManager.builder(chatStore, (session, user) -> null)
                .maxCachedChats(10)
                .cacheIdleMinutes(60)
                .turnStore(turnStore)
                .leases(TurnLeaseService.disabled())
                .events(new InMemoryTurnEventBus())
                .nodeId("node-a")
                .heartbeatSeconds(10)
                .turnDeadlineMinutes(30)
                .progressTimeoutSeconds(300)
                .turnRetentionDays(retentionDays)
                .turnCleanupIntervalMinutes(cleanupIntervalMinutes)
                .build();
    }

    private String createTurn(String turnId, int ageDays) {
        LocalDateTime started = LocalDateTime.now().minusDays(ageDays);
        turnStore.create(
                new ChatTurn(
                        turnId,
                        sessionId,
                        USER_ID,
                        0L,
                        0L,
                        ChatTurn.SUCCEEDED,
                        "node-a",
                        0L,
                        0L,
                        null,
                        started,
                        started,
                        null,
                        null,
                        started));
        return turnId;
    }
}
