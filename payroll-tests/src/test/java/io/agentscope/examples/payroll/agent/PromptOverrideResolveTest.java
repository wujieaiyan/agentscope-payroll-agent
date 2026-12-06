package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.prompt.PromptCatalog;
import io.agentscope.examples.payroll.prompt.PromptLibrary;
import io.agentscope.examples.payroll.prompt.PromptOverridePolicy;
import io.agentscope.examples.payroll.prompt.PromptSafetyAnchors;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** G2 解析层：白名单、灰度落桶、安全锚点与快照替换的边界行为。 */
class PromptOverrideResolveTest {

    private static final String KEY = "common-rules";

    @AfterEach
    void resetSnapshot() {
        PromptLibrary.installSnapshot(Map.of());
    }

    @Test
    @DisplayName("白名单是唯一档位来源：不在白名单的键即使 enabled+all 也不生效")
    void whitelistGatesEverything() {
        PromptOverridePolicy policy = PromptOverridePolicy.of(true, "all", KEY, "inst-a");

        assertTrue(policy.isTunable(KEY));
        assertTrue(policy.shouldOverride(KEY));
        assertFalse(policy.isTunable("general-rules"));
        assertFalse(policy.shouldOverride("general-rules"));
    }

    @Test
    @DisplayName("总开关关闭时一律不覆盖，rollout 取值不改变结论")
    void disabledNeverOverrides() {
        PromptOverridePolicy policy = PromptOverridePolicy.of(false, "sometimes", KEY, "inst-a");

        assertFalse(policy.shouldOverride(KEY));
        assertTrue(policy.rollout().isOff(), "非法取值应退化为 off");
    }

    @Test
    @DisplayName("off/percent:0 不生效，all/percent:100 生效；percent 落桶对同一实例稳定")
    void rolloutSemantics() {
        assertFalse(policy("off").shouldOverride(KEY));
        assertFalse(policy("percent:0").shouldOverride(KEY));
        assertTrue(policy("all").shouldOverride(KEY));
        assertTrue(policy("percent:100").shouldOverride(KEY));

        PromptOverridePolicy half = policy("percent:50");
        boolean first = half.shouldOverride(KEY);
        for (int i = 0; i < 20; i++) {
            assertEquals(first, half.shouldOverride(KEY), "同一实例同一键必须稳定落桶");
        }

        int hit = 0;
        int total = 200;
        for (int i = 0; i < total; i++) {
            if (PromptOverridePolicy.of(true, "percent:50", KEY, "instance-" + i)
                    .shouldOverride(KEY)) {
                hit++;
            }
        }
        assertTrue(hit > 50 && hit < 150, "200 个实例的 50% 灰度命中数异常：" + hit);
    }

    @Test
    @DisplayName("实例标识显式配置优先，空白时回退到主机名且非空")
    void instanceIdResolution() {
        assertEquals("node-7", PromptOverridePolicy.of(true, "off", "", " node-7 ").instanceId());
        assertFalse(PromptOverridePolicy.of(true, "off", "", "  ").instanceId().isBlank());
    }

    @Test
    @DisplayName("锚点从基线标题推导：缺「绝对规则」的覆盖稿被拒，保留则通过")
    void safetyAnchorsFollowBaselineHeadings() {
        String baseline = PromptLibrary.baseline(KEY);
        assertTrue(PromptSafetyAnchors.requiredHeadings(baseline).contains("绝对规则"));

        String missing = "# 改写稿\n\n没有安全段落";
        assertTrue(PromptSafetyAnchors.missing(baseline, missing).contains("绝对规则"));
        PayrollException error =
                assertThrows(
                        PayrollException.class,
                        () -> PromptSafetyAnchors.validate(baseline, missing));
        assertTrue(error.getMessage().contains("绝对规则"), error.getMessage());

        String kept = "## 绝对规则\n\n照旧必须确认后再写库。";
        assertTrue(PromptSafetyAnchors.missing(baseline, kept).isEmpty());
        PromptSafetyAnchors.validate(baseline, kept);

        // 基线本身没有安全类标题时不产生约束，避免误伤纯风格类提示词。
        assertTrue(
                PromptSafetyAnchors.requiredHeadings(PromptLibrary.baseline("intent-extractor"))
                        .isEmpty());
    }

    @Test
    @DisplayName("快照热替换：命中返回覆盖正文，清空后与基线逐字节一致")
    void snapshotReplacementIsByteIdenticalWhenEmpty() {
        String baseline = PromptLibrary.baseline(KEY);
        String baselineFingerprint = PromptLibrary.fingerprint();

        PromptLibrary.installSnapshot(Map.of(KEY, "覆盖稿\r\n第二行"));
        assertEquals("覆盖稿\n第二行", PromptLibrary.get(KEY), "快照正文应统一为 LF");
        assertEquals(1, PromptLibrary.snapshotSize());
        assertNotEquals(baselineFingerprint, PromptLibrary.fingerprint());

        PromptLibrary.installSnapshot(Map.of());
        assertEquals(baseline, PromptLibrary.get(KEY));
        assertEquals(0, PromptLibrary.snapshotSize());
        assertEquals(baselineFingerprint, PromptLibrary.fingerprint());
    }

    @Test
    @DisplayName("目录登记与 prompts/ 下的 md 文件一一对应，漏登记会让管理台看不到")
    void catalogCoversEveryPromptFile() throws Exception {
        assertEquals(26, PromptCatalog.keys().size());
        assertTrue(PromptCatalog.known(KEY));
        assertFalse(PromptCatalog.known("no-such-prompt"));
        assertEquals("prompts/common-rules.md", PromptCatalog.baselinePath(KEY));

        for (String key : PromptCatalog.keys()) {
            assertFalse(PromptCatalog.baseline(key).isBlank(), "基线为空：" + key);
            assertEquals(64, PromptCatalog.baselineHash(key).length());
        }

        URL dir = PromptLibrary.class.getClassLoader().getResource("prompts");
        if (dir == null || !"file".equals(dir.getProtocol())) {
            return;
        }
        try (Stream<Path> files = Files.list(Path.of(dir.toURI()))) {
            List<String> onDisk =
                    files.filter(path -> path.getFileName().toString().endsWith(".md"))
                            .map(path -> path.getFileName().toString().replace(".md", ""))
                            .sorted()
                            .toList();
            assertEquals(List.copyOf(PromptCatalog.keys()), onDisk, "目录与 prompts 文件不一致");
        }
    }

    private static PromptOverridePolicy policy(String rollout) {
        return PromptOverridePolicy.of(true, rollout, KEY, "instance-a");
    }
}
