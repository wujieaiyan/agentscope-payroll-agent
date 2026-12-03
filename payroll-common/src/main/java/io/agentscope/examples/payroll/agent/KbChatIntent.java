package io.agentscope.examples.payroll.agent;

import java.util.List;
import java.util.Locale;

/**
 * 判断问题是否应走知识库检索；默认检索全部可读库，不再依赖显式绑定。
 *
 * <p>薪酬数据类问题优先：只要出现工资/核算/个税等词，即使同时提到“政策”也不进入 KB 路由，
 * 避免把工资计算拉进制度问答；其余命中制度、流程、条款、休假、报销等关键词的按 KB 问题处理。
 */
public final class KbChatIntent {

    /** 安全边界：薪酬词表不可被外部词表覆盖，与基线 JSON 逐项绑定校验。 */
    private static final List<String> PAYROLL_MARKERS =
            List.of(
                    "工资", "薪资", "薪酬", "核算", "个税", "社保", "公积金", "计算", "应发", "实发",
                    "扣款", "工资条", "发薪", "发放", "打款", "入账");

    private KbChatIntent() {
    }

    static List<String> payrollMarkers() {
        return PAYROLL_MARKERS;
    }

    public static boolean matches(String question) {
        String text = question == null ? "" : question.trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return false;
        }
        if (containsAny(text, PAYROLL_MARKERS)) {
            return false;
        }
        KbLexicon.Snapshot lexicon = KbLexicon.snapshot();
        if (containsAny(text, lexicon.creativeMarkers())
                && !containsAny(text, lexicon.kbExplicitMarkers())) {
            return false;
        }
        return containsAny(text, lexicon.kbMarkers());
    }

    /** 薪酬类判定供 L0 路由复用；词表与 {@link #matches} 保持同一份，避免两处漂移。 */
    public static boolean isPayroll(String question) {
        String text = question == null ? "" : question.trim().toLowerCase(Locale.ROOT);
        return !text.isEmpty() && containsAny(text, PAYROLL_MARKERS);
    }

    private static boolean containsAny(String text, List<String> keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
