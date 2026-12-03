package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbLexiconTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> LOCKED =
            List.of("payroll_markers", "follow_up_markers");

    @TempDir Path dir;

    @BeforeEach
    void setUp() {
        KbLexicon.configure("", 1000);
    }

    @AfterEach
    void tearDown() {
        KbLexicon.configure("", 1000);
    }

    @Test
    @DisplayName("基线从 classpath 加载，指纹稳定且包含现有词")
    void baselineLoads() {
        KbLexicon.Snapshot base = KbLexicon.snapshot();
        assertEquals(base.fingerprint(), KbLexicon.snapshot().fingerprint());
        assertEquals(12, base.fingerprint().length());
        assertTrue(base.kbMarkers().contains("年假"));
        assertTrue(base.actionMarkers().contains("导出"));
        assertTrue(base.strongOtherMarkers().contains("视频"));
        assertFalse(base.kbMarkers().contains("工资"));
    }

    @Test
    @DisplayName("外部文件整份替换可运营词表，锁定词表继承常量")
    void externalReplacesOperationalSections() throws IOException {
        KbLexicon.Snapshot base = KbLexicon.snapshot();
        Map<String, Object> sections = sections(base);
        sections.put("kb_markers", List.of("专项制度"));
        Path file = writePolicy("ext.1", sections, null);
        KbLexicon.configure(file.toString(), 1000);

        KbLexicon.Snapshot current = KbLexicon.snapshot();
        assertNotEquals(base.fingerprint(), current.fingerprint());
        assertEquals("ext.1", current.version());
        assertEquals(List.of("专项制度"), current.kbMarkers());
        assertTrue(KbChatIntent.matches("专项制度怎么规定"));
        assertFalse(KbChatIntent.matches("年假怎么算"));
    }

    @Test
    @DisplayName("缺失的外部文件回落基线")
    void missingFileFallsBackToBaseline() {
        KbLexicon.Snapshot base = KbLexicon.snapshot();
        KbLexicon.configure(dir.resolve("absent.json").toString(), 1000);
        assertEquals(base.fingerprint(), KbLexicon.snapshot().fingerprint());
    }

    @Test
    @DisplayName("locked 被篡改时整份拒绝")
    void tamperedLockedRejected() throws IOException {
        KbLexicon.Snapshot base = KbLexicon.snapshot();
        Map<String, Object> root = root("bad-locked", List.of("payroll_markers"), sections(base));
        Path file = write(fileName("bad-locked"), root);

        KbLexicon.configure(file.toString(), 1000);
        assertEquals(base.fingerprint(), KbLexicon.snapshot().fingerprint());
    }

    @Test
    @DisplayName("外部文件改动薪酬词表时整份拒绝")
    void payrollOverrideRejected() throws IOException {
        KbLexicon.Snapshot base = KbLexicon.snapshot();
        Map<String, Object> sections = sections(base);
        sections.put("payroll_markers", List.of("底薪"));
        Path file = write(fileName("bad-payroll"), root("bad", LOCKED, sections));

        KbLexicon.configure(file.toString(), 1000);
        assertEquals(base.fingerprint(), KbLexicon.snapshot().fingerprint());
        assertTrue(KbChatIntent.isPayroll("工资怎么算"));
    }

    @Test
    @DisplayName("缺少任一可运营词表组时整份拒绝")
    void missingSectionRejected() throws IOException {
        KbLexicon.Snapshot base = KbLexicon.snapshot();
        Map<String, Object> sections = sections(base);
        sections.remove("action_markers");
        Path file = write(fileName("missing"), root("missing", LOCKED, sections));

        KbLexicon.configure(file.toString(), 1000);
        assertEquals(base.fingerprint(), KbLexicon.snapshot().fingerprint());
    }

    @Test
    @DisplayName("空项、重复项、未知组与未知顶层字段直接判非法")
    void schemaViolationsRejected() throws IOException {
        KbLexicon.Snapshot base = KbLexicon.snapshot();

        Map<String, Object> empty = sections(base);
        empty.put("kb_markers", List.of("年假", " "));
        assertThrows(
                IllegalArgumentException.class,
                () -> KbLexicon.parse(JSON.writeValueAsString(root("x", LOCKED, empty)), false));

        Map<String, Object> duplicate = sections(base);
        duplicate.put("kb_markers", List.of("年假", "年假"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KbLexicon.parse(
                                JSON.writeValueAsString(root("x", LOCKED, duplicate)), false));

        Map<String, Object> unknownSection = sections(base);
        unknownSection.put("salary_markers", List.of("底薪"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KbLexicon.parse(
                                JSON.writeValueAsString(root("x", LOCKED, unknownSection)),
                                false));

        Map<String, Object> unknownField = root("x", LOCKED, sections(base));
        unknownField.put("password", "should-not-be-here");
        assertThrows(
                IllegalArgumentException.class,
                () -> KbLexicon.parse(JSON.writeValueAsString(unknownField), false));
    }

    @Test
    @DisplayName("超过 64KB 的外部文件被拒绝")
    void oversizedFileRejected() throws IOException {
        KbLexicon.Snapshot base = KbLexicon.snapshot();
        Path file = dir.resolve("huge.json");
        Files.writeString(file, "{\"version\":\"" + "x".repeat(70 * 1024) + "\"}");

        KbLexicon.configure(file.toString(), 1000);
        assertEquals(base.fingerprint(), KbLexicon.snapshot().fingerprint());
    }

    private Path writePolicy(
            String version, Map<String, Object> sections, Map<String, Object> extras)
            throws IOException {
        Map<String, Object> root = root(version, LOCKED, sections);
        if (extras != null) {
            root.putAll(extras);
        }
        return write(fileName(version), root);
    }

    private Map<String, Object> root(
            String version, List<String> locked, Map<String, Object> sections) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", version);
        root.put("locked", locked);
        root.put("sections", sections);
        return root;
    }

    private Path write(String name, Map<String, Object> root) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(
                file, JSON.writeValueAsString(root), StandardCharsets.UTF_8);
        return file;
    }

    private static String fileName(String version) {
        return version.replace('.', '-') + ".json";
    }

    private static Map<String, Object> sections(KbLexicon.Snapshot base) {
        Map<String, Object> sections = new LinkedHashMap<>();
        sections.put("kb_markers", base.kbMarkers());
        sections.put("creative_markers", base.creativeMarkers());
        sections.put("kb_explicit_markers", base.kbExplicitMarkers());
        sections.put("action_markers", base.actionMarkers());
        sections.put("explicit_markers", base.explicitMarkers());
        sections.put("strong_other_markers", base.strongOtherMarkers());
        return sections;
    }
}
