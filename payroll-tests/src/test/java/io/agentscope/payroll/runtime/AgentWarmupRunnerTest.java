package io.agentscope.payroll.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.skill.RoleSkills;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AgentWarmupRunnerTest {

    @Test
    @DisplayName("只预热在线非流水线智能体，离线与流水线被排除")
    void selectsOnlineNonPipelineAgents() {
        List<AgentDefinition> agents =
                List.of(
                        agent("online-single", AgentDefinition.STATUS_ONLINE, List.of("kb-read")),
                        agent("offline-single", AgentDefinition.STATUS_OFFLINE, List.of("kb-read")),
                        agent(
                                "online-pipeline",
                                AgentDefinition.STATUS_ONLINE,
                                List.of(RoleSkills.CALCULATOR)));

        List<AgentDefinition> targets = AgentWarmupRunner.selectTargets(agents, 8);

        assertEquals(1, targets.size());
        assertEquals("online-single", targets.get(0).id());
    }

    @Test
    @DisplayName("超过上限时按顺序截断")
    void capsAtMax() {
        List<AgentDefinition> agents = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            agents.add(agent("a" + i, AgentDefinition.STATUS_ONLINE, List.of("kb-read")));
        }

        assertEquals(3, AgentWarmupRunner.selectTargets(agents, 3).size());
    }

    @Test
    @DisplayName("没有候选时返回空列表")
    void emptyWhenNoneEligible() {
        assertTrue(
                AgentWarmupRunner.selectTargets(
                                List.of(
                                        agent(
                                                "off",
                                                AgentDefinition.STATUS_OFFLINE,
                                                List.of("kb-read"))),
                                8)
                        .isEmpty());
    }

    private static AgentDefinition agent(String id, String status, List<String> skillIds) {
        return new AgentDefinition(
                id,
                id,
                null,
                null,
                List.of(),
                skillIds,
                AgentDefinition.VISIBILITY_PUBLIC,
                status,
                "tester",
                null,
                null);
    }
}
