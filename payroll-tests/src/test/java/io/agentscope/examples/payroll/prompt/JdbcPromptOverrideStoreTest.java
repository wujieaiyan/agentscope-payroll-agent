package io.agentscope.examples.payroll.prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** G2 存储层：版本只追加、指针前移、revision 冲突与清除。 */
@Tag("integration")
class JdbcPromptOverrideStoreTest {

    private static final String KEY = "common-rules";
    private static final String BASELINE_PATH = "prompts/common-rules.md";

    private PromptOverrideStore store;

    @BeforeEach
    void setUp() {
        PayrollDatabase database = MySqlTestDatabase.openDatabase("jdbc-prompt-" + System.nanoTime());
        store = PayrollMappers.forDatabase(database).promptOverrideStore();
    }

    @Test
    @DisplayName("首次保存建定义与 v1，revision 从 1 开始，正文与指纹可回读")
    void firstSaveCreatesDefinitionAndVersionOne() {
        String emptyFingerprint = store.fingerprint();

        PromptOverrideStore.Definition saved =
                store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv1", "首版", "alice", "");

        assertEquals(KEY, saved.key());
        assertEquals(1, saved.currentVersionNo());
        assertEquals(1, saved.revision());
        assertEquals("alice", saved.updatedBy());
        assertEquals("## 绝对规则\nv1", store.currentBody(KEY).orElseThrow());
        assertEquals(1, store.versions(KEY).size());
        assertNotEquals(emptyFingerprint, store.fingerprint());
    }

    @Test
    @DisplayName("再次保存追加 v2 并前移指针，旧版本保留且不再是 current")
    void secondSaveAppendsVersion() {
        store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv1", "", "alice", "");
        PromptOverrideStore.Definition saved =
                store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv2", "改措辞", "bob", "1");

        assertEquals(2, saved.currentVersionNo());
        assertEquals(2, saved.revision());
        assertEquals("bob", saved.updatedBy());
        assertEquals("hash-1", saved.baselineHash(), "基线指纹只在首次保存时记录");

        List<PromptOverrideStore.Version> versions = store.versions(KEY);
        assertEquals(2, versions.size());
        assertEquals(2, versions.get(0).versionNo());
        assertTrue(versions.get(0).current());
        assertEquals("改措辞", versions.get(0).changeNote());
        assertEquals(1, versions.get(1).versionNo());
        assertFalse(versions.get(1).current());
        assertEquals("## 绝对规则\nv1", versions.get(1).bodyMd());
    }

    @Test
    @DisplayName("过期 revision 抛 409 且带回当前值，写入不落库")
    void staleRevisionConflicts() {
        store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv1", "", "alice", "");
        store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv2", "", "alice", "1");

        PayrollConflictException conflict =
                assertThrows(
                        PayrollConflictException.class,
                        () ->
                                store.save(
                                        KEY,
                                        BASELINE_PATH,
                                        "hash-1",
                                        "## 绝对规则\nv3",
                                        "",
                                        "carol",
                                        "1"));
        assertEquals("2", conflict.currentRevision());
        assertEquals(2, store.versions(KEY).size());
        assertEquals("## 绝对规则\nv2", store.currentBody(KEY).orElseThrow());
    }

    @Test
    @DisplayName("回滚只前移指针、不新增版本；回滚到当前版本被拒绝")
    void rollbackMovesPointerOnly() {
        store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv1", "", "alice", "");
        store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv2", "", "alice", "1");

        PayrollException alreadyCurrent =
                assertThrows(
                        PayrollException.class, () -> store.rollback(KEY, 2, "bob", "2"));
        assertTrue(alreadyCurrent.getMessage().contains("无需回滚"), alreadyCurrent.getMessage());

        PromptOverrideStore.Definition restored = store.rollback(KEY, 1, "bob", "2");
        assertEquals(1, restored.currentVersionNo());
        assertEquals(3, restored.revision());
        assertEquals("bob", restored.updatedBy());
        assertEquals("## 绝对规则\nv1", store.currentBody(KEY).orElseThrow());
        assertEquals(2, store.versions(KEY).size(), "回滚不应产生新版本行");
        assertTrue(store.versions(KEY).get(1).current());
    }

    @Test
    @DisplayName("清除删除定义与全部版本，删完后可从头建 v1")
    void clearRemovesEverything() {
        store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv1", "", "alice", "");
        store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv2", "", "alice", "1");
        String beforeClear = store.fingerprint();

        assertTrue(store.clear(KEY, "2"));
        assertTrue(store.definition(KEY).isEmpty());
        assertTrue(store.versions(KEY).isEmpty());
        assertTrue(store.currentBody(KEY).isEmpty());
        assertNotEquals(beforeClear, store.fingerprint());
        assertFalse(store.clear(KEY, ""), "不存在时返回 false");

        PromptOverrideStore.Definition fresh =
                store.save(KEY, BASELINE_PATH, "hash-1", "## 绝对规则\nv1", "", "alice", "");
        assertEquals(1, fresh.currentVersionNo());
        assertEquals(1, fresh.revision());
    }

    @Test
    @DisplayName("空正文与超长变更说明在写库前被拒绝")
    void rejectsInvalidInput() {
        assertThrows(
                PayrollException.class, () -> store.save(KEY, BASELINE_PATH, "", "  ", "", "a", ""));
        assertThrows(
                PayrollException.class,
                () ->
                        store.save(
                                KEY,
                                BASELINE_PATH,
                                "",
                                "## 绝对规则",
                                "x".repeat(201),
                                "a",
                                ""));
        assertTrue(store.definition(KEY).isEmpty());
    }
}
