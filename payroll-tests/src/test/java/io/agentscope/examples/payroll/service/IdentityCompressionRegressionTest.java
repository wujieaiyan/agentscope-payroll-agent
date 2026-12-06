package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.ChatContextSnapshot;
import io.agentscope.examples.payroll.domain.ChatMessage;
import io.agentscope.examples.payroll.domain.IdentitySnapshot;
import io.agentscope.examples.payroll.domain.PayrollPolicy;
import io.agentscope.examples.payroll.memory.VectorMemoryService;
import io.agentscope.examples.payroll.repository.ChatContextStore;
import io.agentscope.examples.payroll.repository.JsonPayrollRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 事故 s=686 回归：20 轮对话压缩后问「我是谁」，答案只能来自实时身份快照。 */
class IdentityCompressionRegressionTest {

    private static final long SESSION_ID = 11L;
    private static final long WATERMARK = 100L;

    /** 压缩器可能产出的身份断言：把核算对象写成提问者本人。 */
    private static final String POLLUTED_SUMMARY =
            "【会话主题】用户就是员工武杰（EMP007）正在查询工资构成，"
                    + "【指代映射】「他」指该员工，"
                    + "【未完成事项】无，"
                    + "【输出偏好】表格优先。";

    private static final IdentitySnapshot ADMIN_UNBOUND =
            IdentitySnapshot.of(
                    new AuthUser(1L, "admin", "系统管理员", "ADMIN", "管理员", 1L, "信息部", Set.of()),
                    "",
                    "",
                    "",
                    0L);
    private static final IdentitySnapshot WUJIE_BOUND =
            IdentitySnapshot.of(
                    new AuthUser(2L, "wujie", "武杰", "EMPLOYEE", "员工", 3L, "研发部", Set.of()),
                    "EMP007",
                    "武杰",
                    "研发部",
                    2L);

    @AfterEach
    void clear() {
        IdentityContext.clear();
    }

    @Test
    @DisplayName("压缩摘要含身份断言时，admin 仍按实时快照答未绑定，不复述武杰")
    void adminAnswerIgnoresPollutedSummary() {
        RecordingStore store = new RecordingStore(POLLUTED_SUMMARY);
        PayrollChatService service = service(store, ADMIN_UNBOUND.userId());

        IdentityContext.set(ADMIN_UNBOUND);
        PayrollChat.Reply reply = service.chat("我是谁");

        assertTrue(reply.reply().contains("系统管理员（账号 admin，角色 管理员）"), reply.reply());
        assertTrue(reply.reply().contains("尚未关联员工档案"), reply.reply());
        assertFalse(reply.reply().contains("EMP007"), reply.reply());
        assertFalse(reply.reply().contains("武杰"), reply.reply());
        assertTrue(reply.tools().isEmpty(), "L0 不应调用工具");
        assertEquals(0, store.saveCalls.get(), "L0 身份问答不写入压缩上下文");
    }

    @Test
    @DisplayName("压缩摘要有污染也不影响已绑定账号的自述")
    void boundAnswerIgnoresPollutedSummary() {
        RecordingStore store = new RecordingStore(POLLUTED_SUMMARY);
        PayrollChatService service = service(store, WUJIE_BOUND.userId());

        IdentityContext.set(WUJIE_BOUND);
        PayrollChat.Reply reply = service.chat("我是谁");

        assertTrue(reply.reply().contains("武杰（账号 wujie，角色 员工）"), reply.reply());
        assertTrue(reply.reply().contains("员工档案是 武杰（EMP007）"), reply.reply());
        assertTrue(reply.reply().contains("部门 研发部"), reply.reply());
        assertTrue(reply.tools().isEmpty(), "L0 不应调用工具");
        assertEquals(0, store.saveCalls.get(), "L0 身份问答不写入压缩上下文");
    }

    @Test
    @DisplayName("20 轮压缩批次供模型提炼；身份断言摘要被质量门拒收")
    void twentyTurnsCompressButRejectIdentityAssertion() {
        ConversationContext context = new ConversationContext("", 0);
        for (int i = 0; i < 20; i++) {
            context.append("第" + (i + 1) + "轮：查一下武杰上个月的工资", "已按工具结果给出工资构成");
        }

        assertTrue(context.needsCompression(), "20 轮应超过压缩阈值");
        List<ConversationContext.Turn> batch = context.compressionBatch();
        assertEquals(12, batch.size(), "单次最多折叠 12 轮");
        String prompt = ConversationContext.summaryPrompt(null, batch);
        assertTrue(prompt.contains("【待压缩对话】"), prompt);
        assertTrue(prompt.contains("第1轮"), prompt);

        assertEquals("IDENTITY_ASSERTION", SummaryQuality.rejectionReason(POLLUTED_SUMMARY));
        assertFalse(SummaryQuality.accepts(POLLUTED_SUMMARY));
    }

    @Test
    @DisplayName("质量门拒收后走 discardOldest，摘要不残留任何身份断言")
    void discardOldestLeavesNoIdentityInSummary() {
        ConversationContext context = new ConversationContext("", 0);
        for (int i = 0; i < 20; i++) {
            context.append("第" + (i + 1) + "轮：查一下武杰上个月的工资", "已按工具结果给出工资构成");
        }
        int batchSize = context.compressionBatch().size();

        // 压缩器返回身份断言摘要，质量门拒收后不调用 applySummary，改为丢弃最旧轮次。
        context.discardOldest(batchSize, "较早对话已省略，本轮以实时工具结果为准。");

        assertEquals(batchSize, context.summarizedTurns());
        assertEquals(20 - batchSize, context.recentTurnCount());
        assertFalse(context.summary().contains("EMP007"), context.summary());
        assertFalse(context.summary().contains("武杰"), context.summary());
        assertFalse(context.summary().contains("用户就是"), context.summary());
    }

    private static PayrollChatService service(ChatContextStore store, long userId) {
        PayrollEngine engine =
                new PayrollEngine(JsonPayrollRepository.demo(), PayrollPolicy.demoPolicy());
        return new PayrollChatService(
                engine, store, SESSION_ID, userId, false, VectorMemoryService.disabled());
    }

    /** 模拟已压缩会话：摘要含污染内容，水位之后的最近消息为空。 */
    private static final class RecordingStore implements ChatContextStore {

        private final String summary;
        private final AtomicInteger saveCalls = new AtomicInteger();

        private RecordingStore(String summary) {
            this.summary = summary;
        }

        @Override
        public ChatContextSnapshot loadContext(long sessionId) {
            return new ChatContextSnapshot(summary, 16, WATERMARK);
        }

        @Override
        public void saveContext(long sessionId, ChatContextSnapshot snapshot) {
            saveCalls.incrementAndGet();
        }

        @Override
        public List<ChatMessage> messages(long sessionId) {
            return new ArrayList<>();
        }
    }
}
