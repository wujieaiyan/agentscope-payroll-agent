package io.agentscope.examples.payroll.agent;

/**
 * 语义路由配置：独立于知识库检索的嵌入模型与索引，避免影响已入库的 KB 向量。
 *
 * <p>超时用于在线判定，失败一律 fail-open 交回 L2 模型路由；种子写入使用更长超时。
 * 阈值非法（越界）直接启动失败，不再静默回退默认值——配置错误必须可见。
 */
public record SemanticRouteSettings(
        boolean enabled,
        double minScore,
        double margin,
        String index,
        int timeoutMs,
        int seedTimeoutSeconds,
        String esUrl,
        String esUsername,
        String esPassword,
        String embeddingBaseUrl,
        String embeddingModel,
        int embeddingDim,
        String topMode,
        boolean shadow,
        double shadowSampleRate,
        String shadowDir,
        String shadowSalt,
        int shadowRetentionDays,
        boolean autoRecover,
        int probeIntervalMs) {

    public static final String TOP_MODE_COLLAPSE = "collapse";
    public static final String TOP_MODE_FULL = "full";

    public SemanticRouteSettings {
        if (minScore <= 0 || minScore >= 1) {
            throw new IllegalArgumentException(
                    "payroll.router.semantic.min-score 必须位于 (0,1)，实际 " + minScore);
        }
        if (margin < 0 || margin >= 1) {
            throw new IllegalArgumentException(
                    "payroll.router.semantic.margin 必须位于 [0,1)，实际 " + margin);
        }
        index = index == null ? "" : index.trim();
        timeoutMs = timeoutMs <= 0 ? 150 : timeoutMs;
        seedTimeoutSeconds = seedTimeoutSeconds <= 0 ? 60 : seedTimeoutSeconds;
        esUrl = esUrl == null || esUrl.isBlank() ? "http://localhost:9200" : esUrl.trim();
        esUsername = esUsername == null ? "" : esUsername.trim();
        esPassword = esPassword == null ? "" : esPassword;
        embeddingBaseUrl =
                embeddingBaseUrl == null || embeddingBaseUrl.isBlank()
                        ? "http://localhost:11434"
                        : embeddingBaseUrl.trim();
        embeddingModel =
                embeddingModel == null || embeddingModel.isBlank()
                        ? "qwen3-embedding:0.6b"
                        : embeddingModel.trim();
        embeddingDim = embeddingDim <= 0 ? 1024 : embeddingDim;
        topMode = topMode == null || topMode.isBlank() ? TOP_MODE_COLLAPSE : topMode.trim();
        if (!TOP_MODE_COLLAPSE.equals(topMode) && !TOP_MODE_FULL.equals(topMode)) {
            throw new IllegalArgumentException(
                    "payroll.router.semantic.top-mode 只能是 collapse 或 full，实际 " + topMode);
        }
        if (shadowSampleRate < 0 || shadowSampleRate > 1) {
            throw new IllegalArgumentException(
                    "payroll.router.semantic.shadow-sample-rate 必须位于 [0,1]，实际 "
                            + shadowSampleRate);
        }
        shadowDir = shadowDir == null || shadowDir.isBlank() ? "logs/semantic-shadow" : shadowDir.trim();
        shadowSalt = shadowSalt == null || shadowSalt.isBlank() ? "payroll-semantic-shadow" : shadowSalt;
        shadowRetentionDays = shadowRetentionDays <= 0 ? 30 : shadowRetentionDays;
        probeIntervalMs = probeIntervalMs <= 0 ? 30_000 : probeIntervalMs;
    }

    /** 兼容旧调用：新增项取默认值，便于测试与外部构造。 */
    public SemanticRouteSettings(
            boolean enabled,
            double minScore,
            double margin,
            String index,
            int timeoutMs,
            int seedTimeoutSeconds,
            String esUrl,
            String esUsername,
            String esPassword,
            String embeddingBaseUrl,
            String embeddingModel,
            int embeddingDim) {
        this(
                enabled,
                minScore,
                margin,
                index,
                timeoutMs,
                seedTimeoutSeconds,
                esUrl,
                esUsername,
                esPassword,
                embeddingBaseUrl,
                embeddingModel,
                embeddingDim,
                TOP_MODE_COLLAPSE,
                false,
                0.1,
                "",
                "",
                30,
                true,
                30_000);
    }

    /** 薪酬桶复用同一套嵌入/ES 配置，只换索引；空索引表示由指纹自动生成。 */
    public SemanticRouteSettings withIndex(String override) {
        return new SemanticRouteSettings(
                enabled,
                minScore,
                margin,
                override,
                timeoutMs,
                seedTimeoutSeconds,
                esUrl,
                esUsername,
                esPassword,
                embeddingBaseUrl,
                embeddingModel,
                embeddingDim,
                topMode,
                shadow,
                shadowSampleRate,
                shadowDir,
                shadowSalt,
                shadowRetentionDays,
                autoRecover,
                probeIntervalMs);
    }

    public boolean collapse() {
        return TOP_MODE_COLLAPSE.equals(topMode);
    }

    public static SemanticRouteSettings disabled() {
        return new SemanticRouteSettings(
                false, 0.50, 0.05, "", 150, 60,
                "", "", "", "", "", 1024,
                TOP_MODE_COLLAPSE, false, 0.1, "", "", 30, true, 30_000);
    }
}
