package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.prompt.PromptLibrary;
import io.agentscope.examples.payroll.prompt.PromptOverridePolicy;
import io.agentscope.examples.payroll.prompt.PromptOverrideStore;
import io.agentscope.payroll.runtime.PromptOverrideRefresher;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** G2 刷新器：关闭时不查库，启用时按白名单装快照，刷新失败保留上一份。 */
class PromptOverrideRefresherTest {

    private static final String KEY = "common-rules";

    @AfterEach
    void resetSnapshot() {
        PromptLibrary.installSnapshot(Map.of());
    }

    @Test
    @DisplayName("关闭时不触库、不起线程，快照保持为空")
    void disabledNeverQueriesStore() {
        ExplodingStore store = new ExplodingStore();
        try (PromptOverrideRefresher refresher =
                new PromptOverrideRefresher(
                        store, PromptOverridePolicy.of(false, "all", KEY, "inst"), 0)) {
            refresher.start();
            assertFalse(refresher.refresh());
        }
        assertEquals(0, store.calls);
        assertEquals(0, PromptLibrary.snapshotSize());
    }

    @Test
    @DisplayName("启用后只装入白名单命中键；指纹不变时不重复替换快照")
    void refreshInstallsTunableOverridesOnly() {
        FakeStore store = new FakeStore();
        store.put(KEY, "## 绝对规则\n覆盖稿");
        store.put("general-rules", "不在白名单也应被忽略");
        PromptOverridePolicy policy = PromptOverridePolicy.of(true, "all", KEY, "inst-a");

        try (PromptOverrideRefresher refresher = new PromptOverrideRefresher(store, policy, 0)) {
            assertTrue(refresher.refresh());
            assertEquals("## 绝对规则\n覆盖稿", PromptLibrary.get(KEY));
            assertEquals(1, PromptLibrary.snapshotSize());
            assertEquals(
                    PromptLibrary.baseline("general-rules"), PromptLibrary.get("general-rules"));

            String fingerprint = PromptLibrary.fingerprint();
            assertFalse(refresher.refresh(), "指纹未变时不应重建快照");
            assertEquals(fingerprint, PromptLibrary.fingerprint());

            store.put(KEY, "## 绝对规则\n覆盖稿 v2");
            assertTrue(refresher.refresh());
            assertEquals("## 绝对规则\n覆盖稿 v2", PromptLibrary.get(KEY));
        }
    }

    @Test
    @DisplayName("刷新失败保留上一份快照，不回退成基线也不清空")
    void failedRefreshKeepsPreviousSnapshot() {
        FakeStore store = new FakeStore();
        store.put(KEY, "## 绝对规则\n覆盖稿");
        PromptOverridePolicy policy = PromptOverridePolicy.of(true, "all", KEY, "inst-a");

        try (PromptOverrideRefresher refresher = new PromptOverrideRefresher(store, policy, 0)) {
            assertTrue(refresher.refresh());
            assertEquals("## 绝对规则\n覆盖稿", PromptLibrary.get(KEY));

            store.fail = true;
            assertThrows(IllegalStateException.class, refresher::refresh);
            assertEquals("## 绝对规则\n覆盖稿", PromptLibrary.get(KEY));
        }
    }

    @Test
    @DisplayName("灰度未命中本实例时快照为空，即使库里有覆盖行")
    void rolloutMissLeavesSnapshotEmpty() {
        FakeStore store = new FakeStore();
        store.put(KEY, "## 绝对规则\n覆盖稿");
        PromptOverridePolicy policy = PromptOverridePolicy.of(true, "off", KEY, "inst-a");

        try (PromptOverrideRefresher refresher = new PromptOverrideRefresher(store, policy, 0)) {
            refresher.start();
            assertEquals(0, PromptLibrary.snapshotSize());
            assertEquals(PromptLibrary.baseline(KEY), PromptLibrary.get(KEY));
        }
    }

    /** 关闭态断言用：任何一次存储访问都意味着策略被绕过。 */
    private static final class ExplodingStore implements PromptOverrideStore {
        int calls;

        @Override
        public List<Definition> definitions() {
            calls++;
            throw new AssertionError("关闭态不应读取定义");
        }

        @Override
        public Optional<Definition> definition(String key) {
            calls++;
            throw new AssertionError("关闭态不应读取定义");
        }

        @Override
        public List<Version> versions(String key) {
            calls++;
            throw new AssertionError("关闭态不应读取版本");
        }

        @Override
        public Optional<String> currentBody(String key) {
            calls++;
            throw new AssertionError("关闭态不应读取正文");
        }

        @Override
        public Definition save(
                String key,
                String baselinePath,
                String baselineHash,
                String bodyMd,
                String changeNote,
                String actor,
                String expectedRevision) {
            calls++;
            throw new AssertionError("关闭态不应写入");
        }

        @Override
        public Definition rollback(String key, int versionNo, String actor, String expectedRevision) {
            calls++;
            throw new AssertionError("关闭态不应写入");
        }

        @Override
        public boolean clear(String key, String expectedRevision) {
            calls++;
            throw new AssertionError("关闭态不应写入");
        }

        @Override
        public String fingerprint() {
            calls++;
            throw new AssertionError("关闭态不应读取指纹");
        }
    }

    private static final class FakeStore implements PromptOverrideStore {
        private final Map<String, String> bodies = new LinkedHashMap<>();
        private String fingerprint = "f-empty";
        boolean fail;

        void put(String key, String body) {
            bodies.put(key, body);
            fingerprint = "f-" + Integer.toHexString(bodies.hashCode());
        }

        @Override
        public List<Definition> definitions() {
            check();
            return bodies.keySet().stream().map(this::row).toList();
        }

        @Override
        public Optional<Definition> definition(String key) {
            check();
            return bodies.containsKey(key) ? Optional.of(row(key)) : Optional.empty();
        }

        @Override
        public List<Version> versions(String key) {
            check();
            return List.of();
        }

        @Override
        public Optional<String> currentBody(String key) {
            check();
            return Optional.ofNullable(bodies.get(key));
        }

        @Override
        public Definition save(
                String key,
                String baselinePath,
                String baselineHash,
                String bodyMd,
                String changeNote,
                String actor,
                String expectedRevision) {
            throw new AssertionError("刷新器不应写入");
        }

        @Override
        public Definition rollback(String key, int versionNo, String actor, String expectedRevision) {
            throw new AssertionError("刷新器不应写入");
        }

        @Override
        public boolean clear(String key, String expectedRevision) {
            throw new AssertionError("刷新器不应写入");
        }

        @Override
        public String fingerprint() {
            check();
            return fingerprint;
        }

        private Definition row(String key) {
            return new Definition(
                    key,
                    "prompts/" + key + ".md",
                    "hash-" + key,
                    1L,
                    1,
                    1,
                    "tester",
                    LocalDateTime.of(2026, 11, 30, 10, 0),
                    "tester",
                    LocalDateTime.of(2026, 11, 30, 10, 0));
        }

        private void check() {
            if (fail) {
                throw new IllegalStateException("模拟数据库不可用");
            }
        }
    }
}
