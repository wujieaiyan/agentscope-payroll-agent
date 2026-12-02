package io.agentscope.examples.payroll.router;

import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.prompt.PromptLibrary;
import java.util.List;

/**
 * 路由提示词装配：基线 instruction + 按问题类型追加的条件段 + 候选/团队/偏好/上一轮快照。
 *
 * <p>只做字符串拼装，不做路由决策。每个段独立走 {@link PromptLibrary#get(String)}，
 * 保留按 key 的覆盖计数与热替换粒度；{@code static final} 会在类加载期固化正文，故一律惰性取值。
 */
final class RoutePromptBuilder {

    private static final int DESCRIPTION_LIMIT = 120;
    private static final int PRIOR_QUESTION_LIMIT = 200;
    private static final int PRIOR_ANSWER_LIMIT = 300;

    private RoutePromptBuilder() {
    }

    private static String base() {
        return PromptLibrary.get("router-instruction");
    }

    /** 仅追加在非薪酬问题上；薪酬问题继续使用基线原文，保证 prompt 可比。 */
    private static String kbSection() {
        return PromptLibrary.get("router-kb-section");
    }

    /** 非薪酬问题的创作类判定：小模型容易把带“写”字的请求一律当办公文书。 */
    private static String creativeSection() {
        return PromptLibrary.get("router-creative-section");
    }

    /** 单独开关：创作类问题不再顺带检索知识库，避免诗词答复引用制度资料。 */
    private static String creativeNoKbSection() {
        return PromptLibrary.get("router-creative-no-kb-section");
    }

    /** 多轮延续：上一轮由某智能体作答后，追问默认留在该智能体。 */
    private static String continuationSection() {
        return PromptLibrary.get("router-continuation-section");
    }

    static String build(
            List<AgentDefinition> agents, boolean teamAvailable, RoutePromptContext context) {
        StringBuilder text = new StringBuilder(base());
        if (!context.payroll()) {
            text.append(kbSection());
            text.append(creativeSection());
            if (context.creativeNoKb()) {
                text.append(creativeNoKbSection());
            }
        }
        text.append("\n候选智能体：\n");
        if (agents.isEmpty()) {
            text.append("- （无可用单智能体）\n");
        } else {
            for (AgentDefinition agent : agents) {
                text.append("- ")
                        .append(agent.id())
                        .append(" | ")
                        .append(nullSafe(agent.name()))
                        .append(" | ")
                        .append(limit(nullSafe(agent.description()), DESCRIPTION_LIMIT))
                        .append(" | tags=")
                        .append(agent.tags())
                        .append('\n');
            }
        }
        text.append("团队可用：").append(teamAvailable ? "是" : "否").append('\n');
        AgentDefinition preferred = context.preferred();
        // 薪酬问题必须优先走核算链路，不注入活跃智能体偏好，保持 prompt 与改造前一致。
        if (!context.payroll() && preferred != null) {
            text.append("当前活跃智能体（默认首选）：")
                    .append(preferred.id())
                    .append(" | ")
                    .append(nullSafe(preferred.name()))
                    .append(" | ")
                    .append(limit(nullSafe(preferred.description()), DESCRIPTION_LIMIT))
                    .append(" | tags=")
                    .append(preferred.tags())
                    .append('\n');
            text.append("默认保留当前活跃智能体；只有用户问题明显属于其他候选的专长")
                    .append("（工资核算、政策制度、数据查询、知识库管理等）时才切换。\n");
        }
        AgentRouter.Prior prior = context.prior();
        if (!context.payroll() && prior.present()) {
            text.append(
                    continuationSection().formatted(
                            limit(prior.question(), PRIOR_QUESTION_LIMIT),
                            prior.agentId(),
                            limit(prior.answer(), PRIOR_ANSWER_LIMIT),
                            prior.agentId()));
        }
        return text.toString();
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    private static String limit(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }
}
