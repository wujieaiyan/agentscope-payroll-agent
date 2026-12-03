package io.agentscope.examples.payroll.agent;

import io.agentscope.examples.payroll.domain.Citation;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 校验回答正文中的 {@code [n]} 角标能否映射到本轮引用。
 *
 * <p>只做检测不做改写：前端本来就不渲染越界角标，这里把越界序号回传给调用方记指标与路由快照，
 * 用于发现模型编造引用。缓存命中的旧答复不参与校验，避免把历史来源当作越界。
 */
public final class CitationGuard {

    private static final Pattern MARK = Pattern.compile("\\[(\\d{1,2})\\]");

    private CitationGuard() {
    }

    /** 返回正文引用了、但本轮引用列表中不存在的序号（按首次出现顺序去重）。 */
    public static List<Integer> invalid(String reply, List<Citation> citations) {
        if (reply == null || reply.isEmpty()) {
            return List.of();
        }
        Set<Integer> known = new LinkedHashSet<>();
        if (citations != null) {
            for (Citation citation : citations) {
                known.add(citation.index());
            }
        }
        Set<Integer> invalid = new LinkedHashSet<>();
        Matcher matcher = MARK.matcher(reply);
        while (matcher.find()) {
            int index = Integer.parseInt(matcher.group(1));
            if (!known.contains(index)) {
                invalid.add(index);
            }
        }
        return List.copyOf(invalid);
    }
}
