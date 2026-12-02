package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.support.Permissions;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AgentOwnerGuardTest {

    /** 模块自带的 globalRegistry 没有子注册表时计数是 no-op，这里挂一个简单注册表断言指标。 */
    private static final SimpleMeterRegistry TEST_REGISTRY = new SimpleMeterRegistry();

    static {
        Metrics.globalRegistry.add(TEST_REGISTRY);
    }

    private static final AuthUser ALICE = user("alice", Permissions.ROLE_HR);
    private static final AuthUser BOB = user("bob", Permissions.ROLE_HR);
    private static final AuthUser ADMIN = user("root", Permissions.ROLE_ADMIN);

    @Test
    @DisplayName("off 模式不检查属主")
    void offSkipsCheck() {
        AgentOwnerGuard.check(
                AgentOwnerGuard.Mode.OFF, agent(AgentDefinition.VISIBILITY_PRIVATE, "alice"), BOB, "修改");
    }

    @Test
    @DisplayName("公开智能体不设属主限制")
    void publicAgentIsOpen() {
        AgentOwnerGuard.check(
                AgentOwnerGuard.Mode.ENFORCE,
                agent(AgentDefinition.VISIBILITY_PUBLIC, "alice"),
                BOB,
                "修改");
    }

    @Test
    @DisplayName("属主与管理员可写私有智能体")
    void ownerAndAdminAllowed() {
        AgentOwnerGuard.check(
                AgentOwnerGuard.Mode.ENFORCE,
                agent(AgentDefinition.VISIBILITY_PRIVATE, "alice"),
                ALICE,
                "修改");
        AgentOwnerGuard.check(
                AgentOwnerGuard.Mode.ENFORCE,
                agent(AgentDefinition.VISIBILITY_PRIVATE, "alice"),
                ADMIN,
                "修改");
    }

    @Test
    @DisplayName("observe 只记指标不拦截")
    void observeRecordsButAllows() {
        double before = deniedCount("observe", "observe-case");
        AgentOwnerGuard.check(
                AgentOwnerGuard.Mode.OBSERVE,
                agent(AgentDefinition.VISIBILITY_PRIVATE, "alice"),
                BOB,
                "observe-case");
        assertEquals(before + 1.0, deniedCount("observe", "observe-case"));
    }

    @Test
    @DisplayName("enforce 拒绝非属主并计数")
    void enforceRejectsNonOwner() {
        double before = deniedCount("enforce", "enforce-case");
        assertThrows(
                PayrollForbiddenException.class,
                () ->
                        AgentOwnerGuard.check(
                                AgentOwnerGuard.Mode.ENFORCE,
                                agent(AgentDefinition.VISIBILITY_PRIVATE, "alice"),
                                BOB,
                                "enforce-case"));
        assertEquals(before + 1.0, deniedCount("enforce", "enforce-case"));
    }

    @Test
    @DisplayName("历史数据属主为空时仅管理员可写")
    void blankOwnerRequiresAdmin() {
        AgentDefinition legacy = agent(AgentDefinition.VISIBILITY_PRIVATE, " ");
        assertThrows(
                PayrollForbiddenException.class,
                () -> AgentOwnerGuard.check(AgentOwnerGuard.Mode.ENFORCE, legacy, ALICE, "删除"));
        AgentOwnerGuard.check(AgentOwnerGuard.Mode.ENFORCE, legacy, ADMIN, "删除");
    }

    @Test
    @DisplayName("非法模式回退 off")
    void invalidModeFallsBackOff() {
        assertEquals(AgentOwnerGuard.Mode.OFF, AgentOwnerGuard.mode("bogus"));
        assertEquals(AgentOwnerGuard.Mode.ENFORCE, AgentOwnerGuard.mode(" Enforce "));
        assertTrue(AgentOwnerGuard.mode(null) == AgentOwnerGuard.Mode.OFF);
    }

    private static double deniedCount(String mode, String action) {
        Counter counter = TEST_REGISTRY.counter(AgentOwnerGuard.METRIC_DENIED, "mode", mode, "action", action);
        return counter.count();
    }

    private static AuthUser user(String name, String role) {
        return new AuthUser(1L, name, name, role, role, null, null, Set.of());
    }

    private static AgentDefinition agent(String visibility, String createdBy) {
        return new AgentDefinition(
                "agent-owner-test",
                "测试智能体",
                "🤖",
                "属主守卫用例",
                java.util.List.of(),
                java.util.List.of(),
                visibility,
                AgentDefinition.STATUS_ONLINE,
                createdBy,
                null,
                null,
                java.util.List.of(),
                java.util.List.of(),
                null,
                java.util.List.of());
    }
}
