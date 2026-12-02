package io.agentscope.examples.payroll.prompt;

import io.agentscope.examples.payroll.domain.PayrollException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 覆盖正文的安全锚点校验（规格 D2）：整篇替换必须保留基线里的安全段落标题。
 *
 * <p>锚点不额外维护清单，而是从基线文件本身推导——基线里有「请求确认」「绝对规则」这类标题，
 * 覆盖稿就必须有同名标题。这样新增安全段落时无需改代码；基线里没有这类段落的提示词
 * （如纯语气类），校验自然是空集，不会误伤。
 *
 * <p>只校验标题、不校验正文：整篇替换允许改措辞，但「安全规则这一节还在」是硬约束。
 */
public final class PromptSafetyAnchors {

    /** 命中任一关键词的 Markdown 标题被视为安全锚点。 */
    private static final List<String> KEYWORDS =
            List.of("绝对规则", "请求确认", "确认", "禁止", "保留", "安全", "红线", "引用", "溯源");

    private static final Pattern HEADING = Pattern.compile("(?m)^#{1,6}[ \\t]+(.+?)[ \\t]*$");

    private PromptSafetyAnchors() {
    }

    /** 基线中必须被覆盖稿保留的段落标题（去重、保序）。 */
    public static List<String> requiredHeadings(String baseline) {
        if (baseline == null || baseline.isBlank()) {
            return List.of();
        }
        Set<String> headings = new LinkedHashSet<>();
        Matcher matcher = HEADING.matcher(baseline);
        while (matcher.find()) {
            String title = normalize(matcher.group(1));
            if (containsKeyword(title)) {
                headings.add(title);
            }
        }
        return List.copyOf(headings);
    }

    /** 覆盖稿缺失的锚点标题；空列表表示通过。 */
    public static List<String> missing(String baseline, String candidate) {
        List<String> required = requiredHeadings(baseline);
        if (required.isEmpty()) {
            return List.of();
        }
        Set<String> present = new LinkedHashSet<>();
        Matcher matcher = HEADING.matcher(candidate == null ? "" : candidate);
        while (matcher.find()) {
            present.add(normalize(matcher.group(1)));
        }
        List<String> missing = new ArrayList<>();
        for (String title : required) {
            if (!present.contains(title)) {
                missing.add(title);
            }
        }
        return missing;
    }

    /** 缺锚点时拒绝保存，并把缺失标题原样带回给编辑者。 */
    public static void validate(String baseline, String candidate) {
        List<String> missing = missing(baseline, candidate);
        if (!missing.isEmpty()) {
            throw new PayrollException("覆盖正文缺少安全锚点段落：" + String.join("、", missing));
        }
    }

    private static boolean containsKeyword(String title) {
        String lower = title.toLowerCase(Locale.ROOT);
        return KEYWORDS.stream().anyMatch(lower::contains);
    }

    private static String normalize(String title) {
        return title.trim().replaceAll("\\s+", " ");
    }
}
