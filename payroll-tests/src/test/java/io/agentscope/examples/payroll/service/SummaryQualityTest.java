package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SummaryQualityTest {

    private static final String VALID =
            "【会话主题】用户询问武杰上个月的工资构成，"
                    + "【指代映射】「他」指武杰（EMP007），"
                    + "【未完成事项】等待确认是否导出工资条，"
                    + "【输出偏好】表格优先。";

    @Test
    @DisplayName("四段齐全且无身份断言的摘要通过")
    void acceptsSectionedSummary() {
        assertTrue(SummaryQuality.accepts(VALID));
        assertNull(SummaryQuality.rejectionReason(VALID));
    }

    @Test
    @DisplayName("空摘要被拒")
    void rejectsEmptySummary() {
        assertEquals("EMPTY", SummaryQuality.rejectionReason(null));
        assertEquals("EMPTY", SummaryQuality.rejectionReason("   "));
        assertFalse(SummaryQuality.accepts(""));
    }

    @Test
    @DisplayName("过短摘要被拒，避免把整段历史折叠成一句空话")
    void rejectsTooShortSummary() {
        assertEquals("TOO_SHORT", SummaryQuality.rejectionReason("【会话主题】无"));
    }

    @Test
    @DisplayName("缺少段标题的自由文本被拒")
    void rejectsSummaryWithoutSections() {
        String freeText = "用户一直在追问上个月的工资构成，并希望看到表格形式的明细数据，等待确认。";

        assertEquals("NO_SECTIONS", SummaryQuality.rejectionReason(freeText));
    }

    @Test
    @DisplayName("把提问者写成员工的摘要被拒（事故 s=686）")
    void rejectsIdentityAssertion() {
        String polluted =
                "【会话主题】用户是本系统的薪酬核算员工，正在查询工资，"
                        + "【指代映射】「他」指该员工，"
                        + "【未完成事项】无。";

        assertEquals("IDENTITY_ASSERTION", SummaryQuality.rejectionReason(polluted));
    }

    @Test
    @DisplayName("超过上限的摘要被拒")
    void rejectsTooLongSummary() {
        String longText = "【会话主题】" + "工".repeat(SummaryQuality.MAX_LENGTH);

        assertEquals("TOO_LONG", SummaryQuality.rejectionReason(longText));
    }
}
