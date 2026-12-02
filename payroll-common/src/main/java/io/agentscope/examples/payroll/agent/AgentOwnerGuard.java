package io.agentscope.examples.payroll.agent;

import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.support.Permissions;
import io.micrometer.core.instrument.Metrics;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 私有智能体的属主写保护（规格 G3）：{@code off} 不检查；{@code observe} 只记录日志与
 * {@code payroll.agent.access.denied} 指标；{@code enforce} 额外拒绝非属主写操作。
 *
 * <p>属主取 {@code createdBy}；历史数据属主为空时按「仅 ADMIN 可改」处理。
 */
public final class AgentOwnerGuard {

    public static final String METRIC_DENIED = "payroll.agent.access.denied";

    private static final Logger log = LoggerFactory.getLogger(AgentOwnerGuard.class);

    public enum Mode {
        OFF,
        OBSERVE,
        ENFORCE;

        public static Mode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return OFF;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                log.warn("[Agent] owner-guard 取值非法（{}），按 off 处理", raw);
                return OFF;
            }
        }
    }

    private AgentOwnerGuard() {
    }

    public static Mode mode(String raw) {
        return Mode.parse(raw);
    }

    /**
     * @param action 中文动作名，用于日志与指标维度（如「修改」「删除」「激活」）
     * @throws PayrollForbiddenException 仅 {@code enforce} 模式下非属主写私有智能体时抛出
     */
    public static void check(Mode mode, AgentDefinition agent, AuthUser user, String action) {
        if (mode == Mode.OFF || agent == null) {
            return;
        }
        if (!AgentDefinition.VISIBILITY_PRIVATE.equals(agent.visibility())) {
            return;
        }
        String operator = user == null ? "" : user.username();
        boolean admin = user != null && Permissions.ROLE_ADMIN.equals(user.roleCode());
        if (admin) {
            return;
        }
        String owner = agent.createdBy();
        boolean blankOwner = owner == null || owner.isBlank();
        boolean isOwner = !blankOwner && owner.equals(operator);
        if (isOwner) {
            return;
        }
        String ownerLabel = blankOwner ? "<空>" : owner;
        Metrics.globalRegistry
                .counter(
                        METRIC_DENIED,
                        "mode",
                        mode.name().toLowerCase(Locale.ROOT),
                        "action",
                        action)
                .increment();
        log.warn(
                "[Agent] 非属主尝试{}私有智能体：agent={} operator={} owner={} mode={}",
                action,
                agent.id(),
                operator.isBlank() ? "<匿名>" : operator,
                ownerLabel,
                mode);
        if (mode == Mode.ENFORCE) {
            throw new PayrollForbiddenException("仅属主或管理员可" + action + "该私有智能体");
        }
    }
}
