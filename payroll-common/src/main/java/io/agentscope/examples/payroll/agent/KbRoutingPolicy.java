package io.agentscope.examples.payroll.agent;

import java.util.List;
import java.util.Locale;

/**
 * L0 确定性知识库路由规则：只决定本轮要不要检索，不改写薪酬链路。
 *
 * <p>规则顺序见 docs/kb-routing-policy-spec.md：薪酬一票终止；行动词只压制追问延续、不终止链路；
 * 显式要求与关键词强制检索；会话绑定只作候选。{@code enabled=false} 时退化为
 * {@link KbChatIntent#matches(String)}，与引入本类之前逐条一致。
 */
public final class KbRoutingPolicy {

    /** 安全边界：追问词表同时决定薪酬路由缓存是否可复用，不可被外部词表覆盖。 */
    private static final List<String> FOLLOW_UP_MARKERS =
            List.of(
                    "再", "继续", "接着", "还有", "它", "其", "这个", "那个", "上述", "上面", "刚才",
                    "该", "前者", "后者");

    private KbRoutingPolicy() {
    }

    static List<String> followUpMarkers() {
        return FOLLOW_UP_MARKERS;
    }

    public enum Decision {
        NONE,
        SKIP_PAYROLL,
        FORCE_EXPLICIT,
        FORCE_FOLLOW_UP,
        FORCE_KEYWORD,
        CANDIDATE_BOUND;

        public boolean forced() {
            return this == FORCE_EXPLICIT || this == FORCE_FOLLOW_UP || this == FORCE_KEYWORD;
        }

        public boolean candidate() {
            return this == CANDIDATE_BOUND;
        }
    }

    public enum Source {
        DISABLED,
        PAYROLL,
        ACTION_GUARD,
        EXPLICIT,
        FOLLOW_UP,
        KEYWORD,
        BOUND,
        DEFAULT
    }

    public record Result(Decision decision, Source source, boolean actionGuard) {

        public boolean forced() {
            return decision.forced();
        }
    }

    public record Options(
            boolean enabled,
            boolean followUp,
            boolean boundCandidate,
            boolean actionGuard,
            int followUpMaxChars) {

        public Options {
            followUpMaxChars = followUpMaxChars <= 0 ? 20 : followUpMaxChars;
        }

        /** 关闭 L0 新规则，行为回到纯关键词。 */
        public static Options disabled() {
            return new Options(false, false, false, false, 20);
        }

        /** 规格默认值：新规则关闭，其余子开关按灰度默认。 */
        public static Options defaults() {
            return new Options(false, true, false, true, 20);
        }
    }

    public static Result decide(String question, boolean bound, boolean lastCited, Options options) {
        Options opts = options == null ? Options.defaults() : options;
        String text = question == null ? "" : question.trim().toLowerCase(Locale.ROOT);
        if (!opts.enabled()) {
            Decision legacy =
                    KbChatIntent.matches(text) ? Decision.FORCE_KEYWORD : Decision.NONE;
            return new Result(legacy, Source.DISABLED, false);
        }
        if (text.isEmpty()) {
            return new Result(Decision.NONE, Source.DEFAULT, false);
        }
        if (KbChatIntent.isPayroll(text)) {
            return new Result(Decision.SKIP_PAYROLL, Source.PAYROLL, false);
        }
        KbLexicon.Snapshot lexicon = KbLexicon.snapshot();
        boolean guard = opts.actionGuard() && containsAny(text, lexicon.actionMarkers());
        if (containsAny(text, lexicon.explicitMarkers())) {
            return new Result(Decision.FORCE_EXPLICIT, Source.EXPLICIT, guard);
        }
        boolean followUp = isFollowUp(text, opts.followUpMaxChars(), lexicon);
        if (opts.followUp() && lastCited && !guard && followUp) {
            return new Result(Decision.FORCE_FOLLOW_UP, Source.FOLLOW_UP, guard);
        }
        if (KbChatIntent.matches(text)) {
            return new Result(Decision.FORCE_KEYWORD, Source.KEYWORD, guard);
        }
        if (opts.boundCandidate() && bound && !guard && followUp) {
            return new Result(Decision.CANDIDATE_BOUND, Source.BOUND, guard);
        }
        return new Result(
                Decision.NONE, guard ? Source.ACTION_GUARD : Source.DEFAULT, guard);
    }

    /**
     * 规格 7.3：含追问指代特征（4.1.1）或长度 ≤ maxChars 的问句语义依赖上一轮上下文，
     * 既不读也不写薪酬路由决策缓存。
     */
    public static boolean routeCacheUnsafe(String question, int maxChars) {
        String text = question == null ? "" : question.trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return true;
        }
        int limit = maxChars <= 0 ? 20 : maxChars;
        return text.length() <= limit || containsAny(text, FOLLOW_UP_MARKERS);
    }

    /** 追问延续或短问句（且无强 OTHER 特征）才视为延续上一轮话题。 */
    private static boolean isFollowUp(String text, int maxChars, KbLexicon.Snapshot lexicon) {
        if (containsAny(text, FOLLOW_UP_MARKERS)) {
            return true;
        }
        return text.length() <= maxChars
                && !containsAny(text, lexicon.strongOtherMarkers());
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
