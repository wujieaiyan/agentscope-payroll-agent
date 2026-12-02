package io.agentscope.examples.payroll.router;

/**
 * 路由装配参数：把原先散落在 6 个构造器里的可选能力收成一份不可变配置。
 *
 * <p>取值语义与历史构造器完全一致：置信度夹到 {@code [0,1]}，TTL 与容量至少为 1；
 * 缓存默认开启（{@link #base(boolean, double)} 即旧的 4/5 参构造器默认值）。
 */
public record AgentRouterSettings(
        boolean enabled,
        double minConfidence,
        boolean creativeNoKb,
        boolean cacheEnabled,
        long cacheTtlSeconds,
        int cacheMaxEntries) {

    public static final long DEFAULT_CACHE_TTL_SECONDS = 300L;
    public static final int DEFAULT_CACHE_MAX_ENTRIES = 512;

    public AgentRouterSettings {
        minConfidence = Math.max(0D, Math.min(1D, minConfidence));
        cacheTtlSeconds = Math.max(1L, cacheTtlSeconds);
        cacheMaxEntries = Math.max(1, cacheMaxEntries);
    }

    /** 默认形态：创作类不检索关闭、路由缓存开启，与改造前的短构造器行为一致。 */
    public static AgentRouterSettings base(boolean enabled, double minConfidence) {
        return new AgentRouterSettings(
                enabled,
                minConfidence,
                false,
                true,
                DEFAULT_CACHE_TTL_SECONDS,
                DEFAULT_CACHE_MAX_ENTRIES);
    }

    public AgentRouterSettings withCreativeNoKb(boolean value) {
        return new AgentRouterSettings(
                enabled, minConfidence, value, cacheEnabled, cacheTtlSeconds, cacheMaxEntries);
    }

    public AgentRouterSettings withCache(boolean enabled, long ttlSeconds, int maxEntries) {
        return new AgentRouterSettings(
                this.enabled, minConfidence, creativeNoKb, enabled, ttlSeconds, maxEntries);
    }
}
