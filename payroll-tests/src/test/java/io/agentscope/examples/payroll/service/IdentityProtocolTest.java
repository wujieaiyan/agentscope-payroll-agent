package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.agentscope.examples.payroll.agent.SemanticRouteClassifier;
import io.agentscope.examples.payroll.agent.SemanticShadowRecorder;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.IdentitySnapshot;
import io.agentscope.examples.payroll.router.AgentRouter;
import io.agentscope.examples.payroll.router.PayrollRouteAdvisor;
import io.agentscope.examples.payroll.support.JsonSupport;
import io.agentscope.examples.payroll.team.ActiveTeamService;
import io.agentscope.payroll.runtime.InternalTurnController;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** 内部提交协议：身份快照的匹配、签名校验与缺省降级。 */
class IdentityProtocolTest {

    private static final long USER_ID = 7L;
    private static final String TOKEN = "protocol-token";

    private final AuditService auditService = mock(AuditService.class);
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(registry);
    }

    @Test
    @DisplayName("快照 user_id 与请求不一致时返回 400 并写审计")
    void rejectsMismatchedUserId() {
        ChatSessionManager manager = mock(ChatSessionManager.class);
        InternalTurnController controller = controller(manager);
        IdentitySnapshot otherUser = IdentitySnapshot.of(user(USER_ID + 1), "", "", "", 0L);

        ResponseEntity<Map<String, Object>> response =
                submit(controller, "turn-1", otherUser);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("身份快照校验失败", response.getBody().get("message"));
        verify(auditService)
                .record(
                        eq("identity.claims.reject"),
                        eq("chat_turn"),
                        eq("turn-1"),
                        isNull(),
                        any());
        assertEquals(
                1.0,
                registry.find(IdentityMetrics.CLAIMS_REJECT).counter().count());
    }

    @Test
    @DisplayName("快照 version 被篡改时返回 400")
    void rejectsTamperedVersion() {
        ChatSessionManager manager = mock(ChatSessionManager.class);
        InternalTurnController controller = controller(manager);
        IdentitySnapshot valid = IdentitySnapshot.of(user(USER_ID), "", "", "", 0L);
        IdentitySnapshot tampered = withVersion(valid, "0000000000000000");

        ResponseEntity<Map<String, Object>> response =
                submit(controller, "turn-2", tampered);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals(
                1.0,
                registry.find(IdentityMetrics.CLAIMS_REJECT).counter().count());
    }

    @Test
    @DisplayName("缺省 identity 时降级旧行为并打点")
    void missingIdentityDegradesAndCounts() {
        ChatSessionManager manager = mock(ChatSessionManager.class);
        InternalTurnController controller = controller(manager);

        ResponseEntity<Map<String, Object>> response = submit(controller, "turn-3", null);

        // 管理器找不到可接管的轮次，返回 409；关键是没有因缺省快照被拒。
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(
                1.0,
                registry.find(IdentityMetrics.CLAIMS_MISSING).counter().count());
    }

    private ResponseEntity<Map<String, Object>> submit(
            InternalTurnController controller, String turnId, IdentitySnapshot identity) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("turn_id", turnId);
        body.put("session_id", 11L);
        body.put("user_id", USER_ID);
        body.put("message", "我是谁");
        body.put("fencing", 1L);
        body.put("owner_node", "web-1");
        if (identity != null) {
            body.put("identity", identity);
        }
        String payload = JsonSupport.toJson(body);
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String signature = InternalAuth.sign(TOKEN, "POST", "/internal/turns", timestamp, payload);
        return controller.submit(timestamp, signature, payload);
    }

    private InternalTurnController controller(ChatSessionManager manager) {
        return new InternalTurnController(
                manager,
                Runnable::run,
                AgentRouter.disabled(),
                null,
                null,
                ActiveTeamService.disabled(),
                SemanticRouteClassifier.disabled("测试未配置"),
                PayrollRouteAdvisor.disabled(),
                SemanticShadowRecorder.disabled(),
                auditService,
                false,
                true,
                false,
                true,
                20,
                TOKEN,
                "all",
                120L);
    }

    private static AuthUser user(long id) {
        return new AuthUser(id, "zhangwei", "张伟", "EMPLOYEE", "员工", 3L, "研发部", Set.of());
    }

    private static IdentitySnapshot withVersion(IdentitySnapshot source, String version) {
        return new IdentitySnapshot(
                source.userId(),
                source.username(),
                source.displayName(),
                source.roleCode(),
                source.roleName(),
                source.departmentId(),
                source.employeeId(),
                source.employeeName(),
                source.employeeDepartment(),
                source.bindingStatus(),
                source.bindingRevision(),
                version);
    }
}
