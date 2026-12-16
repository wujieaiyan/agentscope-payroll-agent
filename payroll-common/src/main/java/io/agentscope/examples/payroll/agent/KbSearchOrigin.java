package io.agentscope.examples.payroll.agent;

/**
 * 本轮用户原始问题文本，只用于 FAQ 高置信匹配；不落审计与日志正文。
 *
 * <p>由对话层每轮写入 {@code RuntimeContext}，节点/团队/图复制会话级键时必须一并复制。
 */
public record KbSearchOrigin(String text) {

    public KbSearchOrigin {
        text = text == null ? "" : text;
    }
}
