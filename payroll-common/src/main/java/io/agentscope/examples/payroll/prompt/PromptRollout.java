package io.agentscope.examples.payroll.prompt;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 实例级灰度（规格 D8）：{@code off} / {@code all} / {@code percent:<0-100>}。
 *
 * <p>判定只在快照刷新时做一次，键是「实例标识 + 提示词键」的稳定哈希：同一实例对同一键永远落同一个桶，
 * 因此扩缩容或重启不会让同一实例在两个版本之间抖动，而不同实例按比例各自独立命中。
 *
 * <p>非法取值一律退回 {@code off} 并告警：灰度开关的正确失败方向是「不覆盖」，而不是「全量覆盖」。
 */
public final class PromptRollout {

    public static final String OFF = "off";
    public static final String ALL = "all";
    public static final String PERCENT_PREFIX = "percent:";

    private static final Logger log = LoggerFactory.getLogger(PromptRollout.class);

    private final String raw;
    private final int percent;

    private PromptRollout(String raw, int percent) {
        this.raw = raw;
        this.percent = percent;
    }

    public static PromptRollout parse(String raw) {
        String text = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty() || OFF.equals(text)) {
            return new PromptRollout(OFF, 0);
        }
        if (ALL.equals(text)) {
            return new PromptRollout(ALL, 100);
        }
        if (text.startsWith(PERCENT_PREFIX)) {
            try {
                int value = Integer.parseInt(text.substring(PERCENT_PREFIX.length()).trim());
                if (value >= 0 && value <= 100) {
                    return new PromptRollout(PERCENT_PREFIX + value, value);
                }
            } catch (NumberFormatException ignored) {
                // 落到下面统一告警
            }
        }
        log.warn("[Prompt] rollout 取值非法（{}），按 off 处理", raw);
        return new PromptRollout(OFF, 0);
    }

    /** 本实例是否对该键加载覆盖版本。 */
    public boolean active(String instanceId, String key) {
        if (percent <= 0) {
            return false;
        }
        if (percent >= 100) {
            return true;
        }
        int bucket = bucketOf(instanceId, key);
        return bucket < percent;
    }

    /** 0-99 稳定落桶：取哈希末 8 个十六进制位；8 位会超出 int 正数范围，按 long 解析再取模。 */
    static int bucketOf(String instanceId, String key) {
        String digest = PromptHashes.sha256Hex((instanceId == null ? "" : instanceId) + "|" + key);
        return (int) (Long.parseLong(digest.substring(digest.length() - 8), 16) % 100);
    }

    public String raw() {
        return raw;
    }

    public boolean isOff() {
        return percent <= 0;
    }

    public String describe() {
        return raw;
    }
}
