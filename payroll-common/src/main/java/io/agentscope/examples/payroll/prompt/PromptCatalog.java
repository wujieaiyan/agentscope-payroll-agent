package io.agentscope.examples.payroll.prompt;

import java.util.List;

/**
 * 已知提示词键的静态目录：管理台要枚举可覆盖的键，而 {@link PromptLibrary} 是按需读文件、不做扫描。
 *
 * <p>键与 {@code payroll-agent/src/main/resources/prompts/*.md} 的文件名一一对应；新增提示词时
 * 必须同时在 {@link #KEYS} 登记，否则管理台看不到它（运行期读取不受影响）。
 */
public final class PromptCatalog {

    private static final List<String> KEYS =
            List.of(
                    "accountant-responsibility",
                    "active-agent-responsibility",
                    "calculator-responsibility",
                    "common-rules",
                    "context-summarizer",
                    "dev-task-rules",
                    "general-rules",
                    "identity-answer",
                    "identity-context",
                    "intent-extractor",
                    "kb-agent-responsibility",
                    "kb-config-guidance",
                    "kb-search-guidance",
                    "pipeline-interaction-rules",
                    "router-continuation-section",
                    "router-creative-no-kb-section",
                    "router-creative-section",
                    "router-instruction",
                    "router-kb-section",
                    "skill-boot-rule",
                    "skill-ready-rule",
                    "skill-tools-gated",
                    "skill-tools-ready",
                    "team-intent-instruction",
                    "team-planner-system",
                    "validator-responsibility");

    private PromptCatalog() {
    }

    public static List<String> keys() {
        return KEYS;
    }

    public static boolean known(String key) {
        return key != null && KEYS.contains(key);
    }

    /** 基线在 classpath 里的相对路径，写进 {@code prompt_definition.baseline_path}。 */
    public static String baselinePath(String key) {
        return "prompts/" + key + ".md";
    }

    public static String baseline(String key) {
        return PromptLibrary.baseline(key);
    }

    /** 当前代码包里的基线指纹；与库里的 {@code baseline_hash} 不一致即为漂移（只告警不阻断）。 */
    public static String baselineHash(String key) {
        return PromptHashes.sha256Hex(baseline(key));
    }
}
