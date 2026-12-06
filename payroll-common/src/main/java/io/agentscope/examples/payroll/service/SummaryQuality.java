package io.agentscope.examples.payroll.service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 摘要质量门：四段结构、长度区间、禁止身份断言。
 *
 * <p>压缩器的自由文本可能把工资核算对象写成提问者（事故 s=686），也可能把金额带进摘要；
 * 未通过时直接走 {@code discardOldest} 降级，宁可不摘要也不污染后续轮次。
 */
public final class SummaryQuality {

    public static final int MIN_LENGTH = 24;
    public static final int MAX_LENGTH = 900;

    private static final List<String> SECTIONS =
            List.of("【会话主题】", "【指代映射】", "【未完成事项】", "【输出偏好】");
    private static final Pattern IDENTITY_ASSERTION =
            Pattern.compile("(用户|你)(就是|是)[^。；\\n]{0,12}(员工|工号)");

    private SummaryQuality() {}

    public static boolean accepts(String summary) {
        return rejectionReason(summary) == null;
    }

    /** 拒收原因；通过时返回 null。 */
    static String rejectionReason(String summary) {
        if (summary == null || summary.isBlank()) {
            return "EMPTY";
        }
        String text = summary.trim();
        if (text.length() < MIN_LENGTH) {
            return "TOO_SHORT";
        }
        if (text.length() > MAX_LENGTH) {
            return "TOO_LONG";
        }
        int sections = 0;
        for (String section : SECTIONS) {
            if (text.contains(section)) {
                sections++;
            }
        }
        if (sections < 2) {
            return "NO_SECTIONS";
        }
        if (IDENTITY_ASSERTION.matcher(text).find()) {
            return "IDENTITY_ASSERTION";
        }
        return null;
    }
}
