package io.agentscope.examples.payroll.router;

import io.agentscope.examples.payroll.domain.AgentDefinition;

/**
 * 路由提示词的条件装配参数。
 *
 * <p>把原先 {@code instruction(...)} 六个位置参数收成一个对象：{@code payroll} 决定是否追加
 * 非薪酬专用段，{@code preferred} 是管理员活跃智能体，{@code creativeNoKb} 是创作类不检索开关，
 * {@code prior} 是上一轮执行记录（空值归一为 {@link AgentRouter.Prior#none()}）。
 */
public record RoutePromptContext(
        boolean payroll, AgentDefinition preferred, boolean creativeNoKb, AgentRouter.Prior prior) {

    public RoutePromptContext {
        prior = prior == null ? AgentRouter.Prior.none() : prior;
    }

    /** 仅区分薪酬/非薪酬问题。 */
    public static RoutePromptContext basic(boolean payroll) {
        return new RoutePromptContext(payroll, null, false, AgentRouter.Prior.none());
    }

    /** 带管理员活跃智能体偏好。 */
    public static RoutePromptContext withPreferred(
            boolean payroll, AgentDefinition preferred) {
        return new RoutePromptContext(payroll, preferred, false, AgentRouter.Prior.none());
    }

    /** 带创作类不检索开关。 */
    public static RoutePromptContext withCreativeNoKb(boolean payroll, boolean creativeNoKb) {
        return new RoutePromptContext(payroll, null, creativeNoKb, AgentRouter.Prior.none());
    }

    /** 带上一轮执行记录；{@code prior} 为空表示无延续上下文。 */
    public static RoutePromptContext withPrior(
            boolean payroll, AgentDefinition preferred, AgentRouter.Prior prior) {
        return new RoutePromptContext(payroll, preferred, false, prior);
    }
}
