package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbLexiconReloadTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> LOCKED =
            List.of("payroll_markers", "follow_up_markers");

    @TempDir Path dir;

    @AfterEach
    void tearDown() {
        KbLexicon.configure("", 1000);
    }

    @Test
    @DisplayName("mtime 变化后热更新生效")
    void hotReloadAppliesNewSections() throws IOException {
        KbLexicon.Snapshot base = KbLexicon.baseline();
        Path file = dir.resolve("kb-policy.json");
        Files.writeString(file, json("v1", List.of("制度A")), StandardCharsets.UTF_8);
        KbLexicon.configure(file.toString(), 1000);
        assertEquals(List.of("制度a"), KbLexicon.snapshot().kbMarkers());

        Files.writeString(file, json("v2", List.of("制度B")), StandardCharsets.UTF_8);
        touch(file, 5_000L);
        KbLexicon.reloadNow();

        assertEquals(List.of("制度b"), KbLexicon.snapshot().kbMarkers());
        assertTrue(KbChatIntent.matches("制度b怎么规定"));
        assertTrue(base.fingerprint().length() == 12);
    }

    @Test
    @DisplayName("热更新解析失败时保留上一版")
    void invalidReloadKeepsLastGood() throws IOException {
        Path file = dir.resolve("kb-policy.json");
        Files.writeString(file, json("v1", List.of("制度A")), StandardCharsets.UTF_8);
        KbLexicon.configure(file.toString(), 1000);
        String good = KbLexicon.snapshot().fingerprint();

        Files.writeString(file, "{\"version\":\"v2\",\"locked\":[", StandardCharsets.UTF_8);
        touch(file, 5_000L);
        KbLexicon.reloadNow();

        assertEquals(good, KbLexicon.snapshot().fingerprint());
        assertEquals(List.of("制度a"), KbLexicon.snapshot().kbMarkers());
    }

    @Test
    @DisplayName("热更新改动锁定词表时保留上一版")
    void tamperedReloadKeepsLastGood() throws IOException {
        Path file = dir.resolve("kb-policy.json");
        Files.writeString(file, json("v1", List.of("制度A")), StandardCharsets.UTF_8);
        KbLexicon.configure(file.toString(), 1000);
        String good = KbLexicon.snapshot().fingerprint();

        Map<String, Object> root = root("v2", LOCKED, List.of("制度B"));
        Map<String, Object> sections = (Map<String, Object>) root.get("sections");
        sections.put("follow_up_markers", List.of("继续"));
        Files.writeString(file, JSON.writeValueAsString(root), StandardCharsets.UTF_8);
        touch(file, 5_000L);
        KbLexicon.reloadNow();

        assertEquals(good, KbLexicon.snapshot().fingerprint());
    }

    @Test
    @DisplayName("文件被删除后保留上一版，不回退到基线")
    void deletedFileKeepsLastGood() throws IOException {
        Path file = dir.resolve("kb-policy.json");
        Files.writeString(file, json("v1", List.of("制度A")), StandardCharsets.UTF_8);
        KbLexicon.configure(file.toString(), 1000);
        String good = KbLexicon.snapshot().fingerprint();

        Files.delete(file);
        KbLexicon.reloadNow();

        assertEquals(good, KbLexicon.snapshot().fingerprint());
    }

    private static String json(String version, List<String> kbMarkers) throws IOException {
        return JSON.writeValueAsString(root(version, LOCKED, kbMarkers));
    }

    private static Map<String, Object> root(
            String version, List<String> locked, List<String> kbMarkers) {
        KbLexicon.Snapshot base = KbLexicon.baseline();
        Map<String, Object> sections = new LinkedHashMap<>();
        sections.put("kb_markers", kbMarkers);
        sections.put("creative_markers", base.creativeMarkers());
        sections.put("kb_explicit_markers", base.kbExplicitMarkers());
        sections.put("action_markers", base.actionMarkers());
        sections.put("explicit_markers", base.explicitMarkers());
        sections.put("strong_other_markers", base.strongOtherMarkers());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", version);
        root.put("locked", locked);
        root.put("sections", sections);
        return root;
    }

    private static void touch(Path file, long offsetMs) throws IOException {
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + offsetMs));
    }
}
