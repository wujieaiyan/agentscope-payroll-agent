package io.agentscope.examples.payroll.agent;

import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP 服务作用域（规格 G1）：{@code global} 保持旧行为——环境里声明的服务对全部智能体可见；
 * {@code declared} 只把智能体 {@code mcpServers} 显式声明的服务注册进工具集。
 *
 * <p>作用域在进程内是单值：由 runtime 启动时按 {@code payroll.mcp.scope} 配置一次，
 * 运行期不热切换，避免同一轮对话里工具集前后不一致。
 */
public final class McpScopeFilter {

    public static final String SCOPE_GLOBAL = "global";
    public static final String SCOPE_DECLARED = "declared";
    public static final String METRIC_FILTERED = "payroll.agent.mcp.filtered";

    private static final Logger log = LoggerFactory.getLogger(McpScopeFilter.class);
    private static final Set<String> SCOPES = Set.of(SCOPE_GLOBAL, SCOPE_DECLARED);

    private static volatile String scope = SCOPE_GLOBAL;

    private McpScopeFilter() {
    }

    public static void configure(String raw) {
        String normalized =
                raw == null || raw.isBlank() ? SCOPE_GLOBAL : raw.trim().toLowerCase(Locale.ROOT);
        if (!SCOPES.contains(normalized)) {
            log.warn("[MCP] 作用域取值非法（{}），回退 global", raw);
            normalized = SCOPE_GLOBAL;
        }
        scope = normalized;
        log.info(
                "[MCP] 作用域={}：{}",
                normalized,
                SCOPE_DECLARED.equals(normalized)
                        ? "仅注册智能体声明的外部服务"
                        : "环境声明的全部外部服务对每个智能体可见");
    }

    public static String currentScope() {
        return scope;
    }

    /**
     * @param agent 目标智能体；{@code null} 表示内置流水线角色，没有可声明的定义
     * @return 本次应注册的外部 MCP 服务，顺序沿用环境声明顺序
     */
    public static List<McpServerConfig> visible(
            AgentDefinition agent, List<McpServerConfig> servers) {
        List<McpServerConfig> all = servers == null ? List.of() : servers;
        if (!SCOPE_DECLARED.equals(scope)) {
            return all;
        }
        if (agent == null || agent.mcpServers().isEmpty() || all.isEmpty()) {
            recordFiltered(all.size());
            return List.of();
        }
        Set<String> declared = new LinkedHashSet<>(agent.mcpServers());
        List<McpServerConfig> visible = new ArrayList<>();
        for (McpServerConfig server : all) {
            if (declared.contains(server.name())) {
                visible.add(server);
            }
        }
        recordFiltered(all.size() - visible.size());
        return List.copyOf(visible);
    }

    private static void recordFiltered(int dropped) {
        if (dropped <= 0) {
            return;
        }
        Counter counter = Metrics.globalRegistry.counter(METRIC_FILTERED);
        counter.increment(dropped);
    }
}
