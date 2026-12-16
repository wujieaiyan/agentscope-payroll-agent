package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.ChatSearchMatch;
import io.agentscope.examples.payroll.domain.ChatSearchResponse;
import io.agentscope.examples.payroll.domain.ChatSearchResult;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

@Tag("integration")
class JdbcChatStoreSearchTest {

    private static final long USER_A = 11L;
    private static final long USER_B = 22L;

    private JdbcChatStore store;

    @BeforeEach
    void setUp() {
        PayrollDatabase database =
                MySqlTestDatabase.openDatabase("chat-search-" + System.nanoTime());
        store = PayrollMappers.forDatabase(database).chatStore();
    }

    @Test
    @DisplayName("检索只返回当前用户的会话，不跨用户泄漏")
    void searchIsScopedToUser() {
        long mine = store.create(USER_A, "个税专项附加扣除").id();
        store.append(mine, JdbcChatStore.ROLE_USER, "专项附加扣除怎么填", List.of(), "test");
        long other = store.create(USER_B, "个税专项附加扣除").id();
        store.append(other, JdbcChatStore.ROLE_USER, "专项附加扣除怎么填", List.of(), "test");

        List<ChatSearchResult> results = search("专项附加扣除", 20);

        assertEquals(1, results.size());
        assertEquals(mine, results.get(0).id());
    }

    @Test
    @DisplayName("标题命中标记 title_matched，且不产生正文片段")
    void titleMatchIsFlagged() {
        long sessionId = store.create(USER_A, "年终奖计税方式").id();

        List<ChatSearchResult> results = search("年终奖", 20);

        assertEquals(1, results.size());
        ChatSearchResult result = results.get(0);
        assertTrue(result.titleMatched());
        assertEquals(0, result.matchCount());
        assertTrue(result.matches().isEmpty());
        assertEquals(sessionId, result.id());
    }

    @Test
    @DisplayName("正文只匹配 USER/ASSISTANT，ERROR 消息不计数也不出片段")
    void bodyMatchIgnoresErrorRole() {
        long sessionId = store.create(USER_A, "政策咨询").id();
        store.append(sessionId, JdbcChatStore.ROLE_USER, "社保基数怎么算", List.of(), "test");
        store.append(sessionId, JdbcChatStore.ROLE_ASSISTANT, "社保基数按月平均工资核定", List.of(), "test");
        store.append(sessionId, JdbcChatStore.ROLE_ERROR, "社保基数计算失败", List.of(), "test");

        List<ChatSearchResult> results = search("社保基数", 20);

        assertEquals(1, results.size());
        ChatSearchResult result = results.get(0);
        assertFalse(result.titleMatched());
        assertEquals(2, result.matchCount());
        assertEquals(2, result.matches().size());
        assertTrue(result.matches().stream().allMatch(match -> !"ERROR".equals(match.role())));
        assertEquals(3, result.messageCount());
    }

    @Test
    @DisplayName("每个会话最多返回两条命中片段，且片段包含关键词")
    void snippetsAreLimitedAndRelevant() {
        long sessionId = store.create(USER_A, "会议纪要").id();
        for (int i = 1; i <= 4; i++) {
            store.append(
                    sessionId,
                    JdbcChatStore.ROLE_USER,
                    "第" + i + "条：奖金发放规则需要再确认",
                    List.of(),
                    "test");
        }

        List<ChatSearchResult> results = search("奖金发放规则", 20);

        assertEquals(1, results.size());
        ChatSearchResult result = results.get(0);
        assertEquals(4, result.matchCount());
        assertEquals(2, result.matches().size());
        for (ChatSearchMatch match : result.matches()) {
            assertTrue(match.snippet().contains("奖金发放规则"), match.snippet());
            assertTrue(match.snippet().length() <= 120, match.snippet());
        }
    }

    @Test
    @DisplayName("LIKE 通配符按字面量处理，不会扩大匹配范围")
    void likeWildcardsAreEscaped() {
        long percent = store.create(USER_A, "比例说明").id();
        store.append(percent, JdbcChatStore.ROLE_USER, "折扣按 10% 计提", List.of(), "test");
        long underscore = store.create(USER_A, "下划线说明").id();
        store.append(underscore, JdbcChatStore.ROLE_USER, "字段 salary_base 的含义", List.of(), "test");
        long plain = store.create(USER_A, "普通说明").id();
        store.append(plain, JdbcChatStore.ROLE_USER, "不含特殊符号的正文", List.of(), "test");

        assertEquals(1, search("%", 20).size());
        assertEquals(1, search("_", 20).size());
        assertEquals(1, search("% 计提", 20).size());
        assertEquals(1, search("salary_base", 20).size());
    }

    @Test
    @DisplayName("关键词大小写不敏感，片段保留原文大小写")
    void searchIsCaseInsensitive() {
        long sessionId = store.create(USER_A, "英文术语").id();
        store.append(sessionId, JdbcChatStore.ROLE_ASSISTANT, "Gross Pay 与 Net Pay", List.of(), "test");

        List<ChatSearchResult> results = search("gross pay", 20);

        assertEquals(1, results.size());
        assertEquals(1, results.get(0).matches().size());
        assertTrue(results.get(0).matches().get(0).snippet().contains("Gross Pay"));
    }

    @Test
    @DisplayName("空关键词与 limit<=0 直接返回空")
    void blankKeywordAndNonPositiveLimitReturnEmpty() {
        long sessionId = store.create(USER_A, "任意会话").id();
        store.append(sessionId, JdbcChatStore.ROLE_USER, "任意内容", List.of(), "test");

        assertTrue(search("   ", 20).isEmpty());
        assertTrue(search(null, 20).isEmpty());
        assertTrue(search("任意", 0).isEmpty());
    }

    @Test
    @DisplayName("结果按更新时间倒序，limit 生效并返回 has_more")
    void resultsAreOrderedAndLimited() {
        long first = store.create(USER_A, "工资 FAQ 一").id();
        store.append(first, JdbcChatStore.ROLE_USER, "FAQ 正文一", List.of(), "test");
        long second = store.create(USER_A, "工资 FAQ 二").id();
        store.append(second, JdbcChatStore.ROLE_USER, "FAQ 正文二", List.of(), "test");
        long third = store.create(USER_A, "工资 FAQ 三").id();
        store.append(third, JdbcChatStore.ROLE_USER, "FAQ 正文三", List.of(), "test");

        List<ChatSearchResult> all = search("FAQ", 20);
        assertEquals(List.of(third, second, first), all.stream().map(ChatSearchResult::id).toList());

        ChatSearchResponse limited = store.search(USER_A, "FAQ", 2);
        assertEquals(List.of(third, second), limited.items().stream().map(ChatSearchResult::id).toList());
        assertTrue(limited.hasMore());

        ChatSearchResponse exact = store.search(USER_A, "FAQ", 3);
        assertEquals(3, exact.items().size());
        assertFalse(exact.hasMore());
    }

    private List<ChatSearchResult> search(String keyword, int limit) {
        return store.search(USER_A, keyword, limit).items();
    }
}
