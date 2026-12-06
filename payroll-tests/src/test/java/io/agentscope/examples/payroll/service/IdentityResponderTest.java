package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.ChatRouting;
import io.agentscope.examples.payroll.domain.IdentitySnapshot;
import io.agentscope.examples.payroll.domain.PayrollPolicy;
import io.agentscope.examples.payroll.memory.VectorMemoryService;
import io.agentscope.examples.payroll.repository.ChatContextStore;
import io.agentscope.examples.payroll.repository.JsonPayrollRepository;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class IdentityResponderTest {

    private static final AuthUser ADMIN =
            new AuthUser(1L, "admin", "系统管理员", "ADMIN", "管理员", 1L, "信息部", Set.of());
    private static final AuthUser WUJIE =
            new AuthUser(2L, "wujie", "武杰", "EMPLOYEE", "员工", 3L, "研发部", Set.of());
    private static final AuthUser SYSTEM =
            new AuthUser(0L, "system", "系统", "ADMIN", "管理员", 0L, "", Set.of());

    private static final IdentitySnapshot ADMIN_UNBOUND = IdentitySnapshot.of(ADMIN, "", "", "", 0L);
    private static final IdentitySnapshot WUJIE_BOUND =
            IdentitySnapshot.of(WUJIE, "EMP007", "武杰", "研发部", 2L);

    private static final List<String> IDENTITY_QUESTIONS =
            List.of(
                    "我是谁",
                    "我是谁？",
                    "我是谁啊",
                    "我是哪位",
                    "我是哪一位",
                    "我是谁呢",
                    "你知道我是谁吗",
                    "你知道我是谁么",
                    "我叫什么",
                    "我叫什么名字",
                    "我叫啥",
                    "我的名字是什么",
                    "我的名字叫什么",
                    "我的名字是啥",
                    "我的账号是什么",
                    "我的账号是哪个",
                    "我的账号是多少",
                    "我的角色是什么",
                    "我是什么角色",
                    "我的工号是什么",
                    "我的工号是多少",
                    "我的员工编号是多少",
                    "我的员工档案是什么",
                    "当前登录用户是谁",
                    "当前登录的是谁",
                    "我属于哪个部门",
                    "我是哪个部门的");

    @Test
    @DisplayName("20 余条身份问法全部命中，且带标点也能归一")
    void matchesIdentityQuestions() {
        assertTrue(IDENTITY_QUESTIONS.size() >= 20);
        for (String question : IDENTITY_QUESTIONS) {
            assertTrue(IdentityResponder.matches(question), "未命中：" + question);
            assertTrue(
                    IdentityResponder.answer(question, ADMIN_UNBOUND).isPresent(),
                    "无答复：" + question);
        }
    }

    @Test
    @DisplayName("包含薪酬词汇的问题不按身份处理")
    void payrollQuestionsAreExcluded() {
        for (String question :
                List.of(
                        "我的工资是多少",
                        "我的工号对应的工资是多少",
                        "我是谁的工资高",
                        "我的薪资条在哪",
                        "我的社保交了多少",
                        "我的考勤记录",
                        "查一下我的绩效奖金")) {
            assertFalse(IdentityResponder.matches(question), "误判为身份：" + question);
            assertTrue(IdentityResponder.answer(question, ADMIN_UNBOUND).isEmpty());
        }
    }

    @Test
    @DisplayName("超长消息即使含触发词也不命中，避免长文误吞")
    void longQuestionIsIgnored() {
        String question = "请结合之前的对话和上下文记录再认真想一想我究竟我是谁好吗谢谢";
        assertTrue(question.length() > 24);
        assertFalse(IdentityResponder.matches(question));
    }

    @Test
    @DisplayName("已绑定账号答复账号与档案，不含薪酬数据")
    void answersBoundAccount() {
        String answer = IdentityResponder.answer("我是谁", WUJIE_BOUND).orElseThrow();

        assertTrue(answer.contains("武杰（账号 wujie，角色 员工）"), answer);
        assertTrue(answer.contains("员工档案是 武杰（EMP007）"), answer);
        assertTrue(answer.contains("部门 研发部"), answer);
        assertFalse(answer.contains("尚未关联"), answer);
        assertFalse(answer.contains("工资是"), answer);
    }

    @Test
    @DisplayName("未绑定账号明确说明未关联，并引导完成绑定")
    void answersUnboundAccount() {
        String answer = IdentityResponder.answer("我是谁", ADMIN_UNBOUND).orElseThrow();

        assertTrue(answer.contains("系统管理员（账号 admin，角色 管理员）"), answer);
        assertTrue(answer.contains("尚未关联员工档案"), answer);
        assertTrue(answer.contains("完成账号与工号绑定"), answer);
        assertFalse(answer.contains("EMP"), answer);
    }

    @Test
    @DisplayName("system 账号使用本地模式文案，不伪造员工档案")
    void answersSystemAccount() {
        IdentitySnapshot snapshot = IdentitySnapshot.of(SYSTEM, "", "", "", 0L);
        String answer = IdentityResponder.answer("我是谁", snapshot).orElseThrow();

        assertTrue(answer.contains("未启用认证的本地模式"), answer);
        assertFalse(answer.contains("EMP"), answer);
    }

    @Test
    @DisplayName("没有身份快照时不猜测身份")
    void skipsWithoutSnapshot() {
        assertTrue(IdentityResponder.answer("我是谁", null).isEmpty());
        assertEquals("", IdentityResponder.contextBlock(null));
    }

    @Test
    @DisplayName("身份块注入账号、角色与档案；未绑定时显示未关联")
    void rendersContextBlock() {
        String boundBlock = IdentityResponder.contextBlock(WUJIE_BOUND);
        assertTrue(boundBlock.contains("账号：wujie（武杰）"), boundBlock);
        assertTrue(boundBlock.contains("角色：员工"), boundBlock);
        assertTrue(boundBlock.contains("员工档案：武杰（EMP007），部门 研发部"), boundBlock);
        assertTrue(boundBlock.contains("【当前登录用户结束】"), boundBlock);

        String unboundBlock = IdentityResponder.contextBlock(ADMIN_UNBOUND);
        assertTrue(unboundBlock.contains("员工档案：未关联"), unboundBlock);
    }

    @Test
    @DisplayName("同一问题重复作答结果稳定，不依赖任何外部调用")
    void answerIsDeterministic() {
        assertEquals(
                IdentityResponder.answer("我是谁", WUJIE_BOUND),
                IdentityResponder.answer("我是谁", WUJIE_BOUND));
    }

    @Test
    @DisplayName("对话链路命中 L0 直接返回，不调用模型与工具")
    void chatAnswersIdentityWithoutModel() {
        PayrollEngine engine = new PayrollEngine(JsonPayrollRepository.demo(), PayrollPolicy.demoPolicy());
        PayrollChatService service =
                new PayrollChatService(
                        engine,
                        ChatContextStore.noop(),
                        0L,
                        7L,
                        false,
                        VectorMemoryService.disabled());
        IdentityContext.set(WUJIE_BOUND);
        try {
            PayrollChat.Reply reply = service.chat("我是谁");

            assertTrue(reply.reply().contains("员工档案是 武杰（EMP007）"), reply.reply());
            assertTrue(reply.tools().isEmpty(), "L0 不应调用任何工具");
            assertTrue(reply.traces().isEmpty(), "L0 不应产生工具追溯");
            assertEquals(ChatRouting.AGENT, reply.routing().path());
            assertTrue(reply.routing().reason().contains("身份问答"), reply.routing().reason());
        } finally {
            IdentityContext.clear();
        }
    }
}
