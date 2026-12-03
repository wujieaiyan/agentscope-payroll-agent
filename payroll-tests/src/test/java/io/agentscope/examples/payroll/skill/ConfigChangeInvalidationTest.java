package io.agentscope.examples.payroll.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.domain.FlowDefinition;
import io.agentscope.examples.payroll.domain.FlowEdge;
import io.agentscope.examples.payroll.domain.FlowNode;
import io.agentscope.examples.payroll.model.ModelConnection;
import io.agentscope.examples.payroll.service.ConfigChangeBus;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 四个 Nacos 注册表接入跨节点失效总线：写入发布、收到变更后丢弃本地快照。 */
class ConfigChangeInvalidationTest {

    private FakeNacosServer nacos;

    @AfterEach
    void stopServer() {
        if (nacos != null) {
            nacos.close();
        }
    }

    @Test
    @DisplayName("四个注册表写入成功后各自向总线发布对应 dataId")
    void everyRegistryPublishesOnWrite() throws IOException {
        nacos = new FakeNacosServer();
        RecordingBus bus = new RecordingBus();

        NacosRuntimeSettings runtime = runtime(bus);
        runtime.activateAgent("agent-a", null);
        assertTrue(bus.published.contains(NacosRuntimeSettings.DATA_ID), bus.published.toString());

        NacosFlowRegistry flows = new NacosFlowRegistry(settings(), runtime, null, bus);
        flows.save(flow("flow-a", "流程A"), "admin");
        assertTrue(bus.published.contains(NacosFlowRegistry.DATA_ID), bus.published.toString());

        ModelConnectionRegistry models = new ModelConnectionRegistry(settings(), null, bus);
        models.saveConnection(connection("dash", "qwen-max"), 0, "admin");
        assertTrue(bus.published.contains(ModelConnectionRegistry.DATA_ID), bus.published.toString());

        NacosAgentRegistry agents = agentRegistry(bus);
        agents.save(agent(null, "新智能体"), "admin");
        assertTrue(bus.published.contains(NacosAgentRegistry.DATA_ID), bus.published.toString());
    }

    @Test
    @DisplayName("收到其它节点的运行时设置变更后立即重载，无需等待 TTL")
    void runtimeSnapshotReloadsAfterRemoteChange() throws IOException {
        nacos = new FakeNacosServer();
        RecordingBus bus = new RecordingBus();
        NacosRuntimeSettings runtime = runtime(bus);
        runtime.activateAgent("agent-a", null);
        assertEquals("agent-a", runtime.activeAgentId());

        // 另一个节点直接改写文档；TTL 未到，本地仍是旧快照。
        nacos.configs.put(
                NacosRuntimeSettings.DATA_ID,
                "{\"mode\":\"AGENT\",\"agentId\":\"agent-b\",\"flowId\":\"\"}");
        assertEquals("agent-a", runtime.activeAgentId(), "TTL 内应沿用旧快照");

        bus.fire(NacosRuntimeSettings.DATA_ID);

        assertEquals("agent-b", runtime.activeAgentId(), "收到变更后应重载为新快照");
    }

    @Test
    @DisplayName("收到智能体定义变更后立即重载，无需等待 TTL")
    void agentSnapshotReloadsAfterRemoteChange() throws IOException {
        nacos = new FakeNacosServer();
        RecordingBus bus = new RecordingBus();

        // 先用同一个 Nacos 写入一个智能体，读者实例随后缓存它。
        agentRegistry(new RecordingBus()).save(agent("agent-x", "X"), "admin");
        NacosAgentRegistry reader = agentRegistry(bus);
        assertTrue(ids(reader.list()).contains("agent-x"), reader.list().toString());

        // 另一个节点整表替换为 agent-y；读者在 TTL 内仍看到旧快照。
        nacos.configs.put(
                NacosAgentRegistry.DATA_ID,
                "[{\"id\":\"agent-y\",\"name\":\"Y\",\"visibility\":\"PUBLIC\","
                        + "\"status\":\"ONLINE\"}]");
        assertTrue(ids(reader.list()).contains("agent-x"), "TTL 内应沿用旧快照");

        bus.fire(NacosAgentRegistry.DATA_ID);

        List<String> after = ids(reader.list());
        assertTrue(after.contains("agent-y"), after.toString());
        assertFalse(after.contains("agent-x"), after.toString());
    }

    private NacosRuntimeSettings runtime(ConfigChangeBus bus) {
        return new NacosRuntimeSettings(settings(), null, bus);
    }

    private NacosAgentRegistry agentRegistry(ConfigChangeBus bus) {
        return new NacosAgentRegistry(
                settings(),
                new NacosRuntimeSettings(settings()),
                null,
                NacosAgentRegistry.SOURCE_NACOS,
                null,
                bus);
    }

    private NacosSkillSettings settings() {
        return new NacosSkillSettings(
                true,
                nacos.url(),
                "payroll-agent",
                "",
                "",
                "",
                Duration.ofSeconds(2),
                Duration.ofSeconds(60));
    }

    private static List<String> ids(List<AgentDefinition> agents) {
        return agents.stream().map(AgentDefinition::id).toList();
    }

    private static AgentDefinition agent(String id, String name) {
        return new AgentDefinition(
                id,
                name,
                "🧾",
                "负责个税测算",
                List.of("税务"),
                List.of(RoleSkills.CALCULATOR),
                AgentDefinition.VISIBILITY_PUBLIC,
                AgentDefinition.STATUS_ONLINE,
                null,
                null,
                null,
                List.of(),
                List.of(),
                null,
                List.of());
    }

    private static FlowDefinition flow(String id, String name) {
        return new FlowDefinition(
                id,
                name,
                "测试流程",
                List.of(
                        new FlowNode("start", FlowNode.TYPE_START, "开始", null, null, null,
                                0.0, 0.0),
                        new FlowNode("a", FlowNode.TYPE_AGENT, "计算", RoleSkills.CALCULATOR,
                                null, null, 0.0, 0.0),
                        new FlowNode("end", FlowNode.TYPE_END, "结束", null, null, null,
                                0.0, 0.0)),
                List.of(new FlowEdge("e1", "start", "a", null),
                        new FlowEdge("e2", "a", "end", null)),
                null,
                null,
                null);
    }

    private static ModelConnection connection(String id, String model) {
        return new ModelConnection(
                id,
                "连接 " + id,
                ModelConnection.PROVIDER_OPENAI,
                "https://api." + id + ".test",
                model,
                "",
                "",
                8192,
                1024,
                0.2,
                120,
                List.of(),
                true,
                null,
                "seed",
                ModelConnection.ORIGIN_STORED);
    }

    /** 只记录发布、可手动触发的总线，模拟「其它节点」发来的失效通知。 */
    private static final class RecordingBus implements ConfigChangeBus {

        private final Map<String, List<Runnable>> listeners = new ConcurrentHashMap<>();
        private final List<String> published = new CopyOnWriteArrayList<>();

        @Override
        public void publish(String target) {
            published.add(target);
        }

        @Override
        public void subscribe(String target, Runnable listener) {
            listeners.computeIfAbsent(target, key -> new CopyOnWriteArrayList<>()).add(listener);
        }

        void fire(String target) {
            for (Runnable listener : listeners.getOrDefault(target, List.of())) {
                listener.run();
            }
        }
    }
}
