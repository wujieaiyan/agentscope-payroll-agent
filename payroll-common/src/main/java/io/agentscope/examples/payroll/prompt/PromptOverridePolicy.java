package io.agentscope.examples.payroll.prompt;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 提示词覆盖策略：总开关 + 可调白名单 + 实例灰度。
 *
 * <p>白名单是「档位」的唯一来源（规格 D3）：不在 {@code tunable-keys} 里的键，即使库里有覆盖行也不生效。
 * 因此撤回某个提示词的可调权限只需改配置，不必删数据。
 *
 * <p>实例标识优先取 {@code PAYROLL_INSTANCE_ID}，否则用主机名；它只影响 percent 灰度落桶，
 * 不影响 off/all 的语义。
 */
public final class PromptOverridePolicy {

    private final boolean enabled;
    private final PromptRollout rollout;
    private final Set<String> tunableKeys;
    private final String instanceId;

    private PromptOverridePolicy(
            boolean enabled, PromptRollout rollout, Set<String> tunableKeys, String instanceId) {
        this.enabled = enabled;
        this.rollout = rollout;
        this.tunableKeys = Set.copyOf(tunableKeys);
        this.instanceId = instanceId;
    }

    public static PromptOverridePolicy of(
            boolean enabled, String rolloutRaw, String tunableKeysCsv, String instanceId) {
        Set<String> keys =
                Arrays.stream(tunableKeysCsv == null ? new String[0] : tunableKeysCsv.split(","))
                        .map(String::trim)
                        .filter(key -> !key.isEmpty())
                        .collect(Collectors.toCollection(LinkedHashSet::new));
        return new PromptOverridePolicy(
                enabled, PromptRollout.parse(rolloutRaw), keys, resolveInstanceId(instanceId));
    }

    /** 环境变量优先，其次是主机名；都拿不到时用常量，保证哈希仍然可复现。 */
    public static String resolveInstanceId(String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String env = System.getenv("PAYROLL_INSTANCE_ID");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "payroll-default";
        }
    }

    public boolean isTunable(String key) {
        return tunableKeys.contains(key);
    }

    /** 该键在本实例是否应使用覆盖版本；写接口用它判断「能不能存」，刷新器用它判断「要不要装」。 */
    public boolean shouldOverride(String key) {
        return enabled && isTunable(key) && rollout.active(instanceId, key);
    }

    public boolean enabled() {
        return enabled;
    }

    public PromptRollout rollout() {
        return rollout;
    }

    public Set<String> tunableKeys() {
        return tunableKeys;
    }

    public String instanceId() {
        return instanceId;
    }
}
