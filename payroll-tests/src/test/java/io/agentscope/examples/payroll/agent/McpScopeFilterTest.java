package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.AgentDefinition;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class McpScopeFilterTest {

    private static final McpServerConfig HR = server("hr");
    private static final McpServerConfig DOC = server("doc");
    private static final List<McpServerConfig> SERVERS = List.of(HR, DOC);

    @AfterEach
    void reset() {
        McpScopeFilter.configure("global");
    }

    @Test
    @DisplayName("global：环境声明的服务对全部智能体可见")
    void globalReturnsAll() {
        McpScopeFilter.configure("global");
        assertEquals(SERVERS, McpScopeFilter.visible(agent(List.of()), SERVERS));
        assertEquals(SERVERS, McpScopeFilter.visible(null, SERVERS));
    }

    @Test
    @DisplayName("declared：只保留智能体声明的服务")
    void declaredFiltersByDeclaration() {
        McpScopeFilter.configure("declared");
        AgentDefinition declared = agent(List.of("doc"));
        assertEquals(List.of(DOC), McpScopeFilter.visible(declared, SERVERS));
    }

    @Test
    @DisplayName("declared：未声明（或内置流水线）不获得任何 MCP 工具")
    void declaredWithoutDeclarationYieldsNone() {
        McpScopeFilter.configure("declared");
        assertTrue(McpScopeFilter.visible(agent(List.of()), SERVERS).isEmpty());
        assertTrue(McpScopeFilter.visible(null, SERVERS).isEmpty());
    }

    @Test
    @DisplayName("declared：声明了环境里不存在的服务时静默忽略")
    void declaredUnknownServerIgnored() {
        McpScopeFilter.configure("declared");
        assertTrue(McpScopeFilter.visible(agent(List.of("ghost")), SERVERS).isEmpty());
    }

    @Test
    @DisplayName("非法作用域回退 global")
    void invalidScopeFallsBackGlobal() {
        McpScopeFilter.configure("bogus");
        assertEquals(McpScopeFilter.SCOPE_GLOBAL, McpScopeFilter.currentScope());
        assertEquals(SERVERS, McpScopeFilter.visible(null, SERVERS));
    }

    private static McpServerConfig server(String name) {
        return new McpServerConfig(
                name,
                "sse",
                "http://localhost:9000/sse",
                null,
                null,
                null,
                Set.of(),
                Set.of(),
                Duration.ofSeconds(5));
    }

    private static AgentDefinition agent(List<String> mcpServers) {
        return new AgentDefinition(
                "agent-mcp-test",
                "MCP 测试智能体",
                "🤖",
                "",
                List.of(),
                List.of(),
                AgentDefinition.VISIBILITY_PUBLIC,
                AgentDefinition.STATUS_ONLINE,
                "tester",
                null,
                null,
                List.of(),
                List.of(),
                null,
                mcpServers);
    }
}
