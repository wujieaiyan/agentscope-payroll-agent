package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ConfigChangeFanoutTest {

    @Test
    @DisplayName("其它实例的消息命中本地监听器并分发")
    void remoteMessageDispatchesToListener() {
        ConfigChangeFanout writer = new ConfigChangeFanout("node-a");
        ConfigChangeFanout reader = new ConfigChangeFanout("node-b");
        AtomicInteger fired = new AtomicInteger();
        reader.subscribe("payroll-agents.json", fired::incrementAndGet);

        assertTrue(reader.accept(writer.encode("payroll-agents.json"), error -> {}));
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("本实例自己发出的消息被丢弃，避免写入后自我失效读到旧快照")
    void selfMessageIgnored() {
        ConfigChangeFanout self = new ConfigChangeFanout("node-a");
        AtomicInteger fired = new AtomicInteger();
        self.subscribe("payroll-flows.json", fired::incrementAndGet);

        assertFalse(self.accept(self.encode("payroll-flows.json"), error -> {}));
        assertEquals(0, fired.get());
    }

    @Test
    @DisplayName("未订阅的目标不触发任何监听")
    void unmatchedTargetDoesNotDispatch() {
        ConfigChangeFanout reader = new ConfigChangeFanout("node-b");
        AtomicInteger fired = new AtomicInteger();
        reader.subscribe("payroll-models.json", fired::incrementAndGet);

        assertFalse(reader.accept(new ConfigChangeFanout("node-a").encode("payroll-agents.json"),
                error -> {}));
        assertEquals(0, fired.get());
    }

    @Test
    @DisplayName("多监听器全部执行，单个异常不影响其余监听并回调 onError")
    void listenerFailureIsolated() {
        ConfigChangeFanout reader = new ConfigChangeFanout("node-b");
        AtomicInteger fired = new AtomicInteger();
        List<RuntimeException> errors = new ArrayList<>();
        reader.subscribe(
                "payroll-runtime-settings.json",
                () -> {
                    throw new IllegalStateException("boom");
                });
        reader.subscribe("payroll-runtime-settings.json", fired::incrementAndGet);

        assertTrue(
                reader.accept(
                        new ConfigChangeFanout("node-a").encode("payroll-runtime-settings.json"),
                        errors::add));
        assertEquals(1, fired.get());
        assertEquals(1, errors.size());
        assertEquals("boom", errors.get(0).getMessage());
    }

    @Test
    @DisplayName("畸形消息（缺分隔符/空实例）不命中也不抛异常")
    void malformedBodyRejected() {
        ConfigChangeFanout reader = new ConfigChangeFanout("node-b");
        AtomicInteger fired = new AtomicInteger();
        reader.subscribe("payroll-agents.json", fired::incrementAndGet);

        assertFalse(reader.accept(null, error -> {}));
        assertFalse(reader.accept("no-separator", error -> {}));
        assertFalse(reader.accept("\u0001payroll-agents.json", error -> {}));
        assertEquals(0, fired.get());
    }
}
