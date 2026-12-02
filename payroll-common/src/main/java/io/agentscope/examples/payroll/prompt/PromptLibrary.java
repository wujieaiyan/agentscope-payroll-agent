package io.agentscope.examples.payroll.prompt;

import io.micrometer.core.instrument.Metrics;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 系统提示词入口：classpath 基线 + 可热替换的运行期覆盖快照。
 *
 * <p>提示词与代码同版本发布；基线文件缺失时直接失败，避免静默退化成没有安全规则的提示词。
 * 覆盖快照由 runtime 的刷新器按 {@link PromptOverridePolicy} 装进来（{@link #installSnapshot}），
 * 为空时行为与改造前逐字节一致——这就是 G2 默认「不生效」的实现方式。
 *
 * <p>{@link #get(String)} 签名保持不变，但调用方必须惰性取值：任何 {@code static final} 字段都会在
 * 类加载期固化，快照热替换后仍读旧正文。24 处调用点已改为惰性访问器，grep
 * {@code static final .*PromptLibrary.get} 应为 0。
 */
public final class PromptLibrary {

    private static final Logger log = LoggerFactory.getLogger(PromptLibrary.class);
    private static final String ROOT = "prompts/";
    /** 覆盖命中计数（规格 §7.2）：键维度用于定位是哪个提示词被灰度覆盖。 */
    public static final String METRIC_HITS = "payroll.prompt.override.hits";

    private static final Map<String, String> CACHE = new ConcurrentHashMap<>();

    /** 不可变快照；空 Map 表示全部走 classpath 基线。 */
    private static volatile Map<String, String> snapshot = Map.of();
    private static volatile String fingerprint = PromptHashes.snapshotFingerprint(Map.of());

    private PromptLibrary() {
    }

    public static String get(String name) {
        String override = snapshot.get(name);
        if (override != null) {
            Metrics.counter(METRIC_HITS, "key", name).increment();
            return override;
        }
        return baseline(name);
    }

    public static String baseline(String name) {
        return CACHE.computeIfAbsent(name, PromptLibrary::read);
    }

    /**
     * 整体替换覆盖快照；{@code null} 或空 Map 表示回到纯基线。
     *
     * <p>快照只放「本实例命中的可调键」：白名单与灰度判定在刷新器里完成，本类不重复判断，
     * 避免「库里有行就生效」这种绕过白名单的路径。
     */
    public static void installSnapshot(Map<String, String> overrides) {
        Map<String, String> next = Map.of();
        if (overrides != null && !overrides.isEmpty()) {
            Map<String, String> copy = new ConcurrentHashMap<>();
            overrides.forEach((key, body) -> copy.put(key, normalize(body)));
            next = Map.copyOf(copy);
        }
        snapshot = next;
        fingerprint = PromptHashes.snapshotFingerprint(next);
        log.info("[Prompt] 覆盖快照已替换：{} 个键，指纹 {}", next.size(), fingerprint);
    }

    /** 进智能体缓存签名的提示词指纹；快照一换，已缓存实例即失效重建。 */
    public static String fingerprint() {
        return fingerprint;
    }

    public static int snapshotSize() {
        return snapshot.size();
    }

    /** 统一为 LF，避免 Windows/CI 检出换行差异改变提示词内容。 */
    static String normalize(String text) {
        return text == null ? "" : text.replace("\r\n", "\n");
    }

    private static String read(String name) {
        String path = ROOT + name + ".md";
        try (InputStream in = PromptLibrary.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("提示词文件缺失：" + path);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            log.debug("[Prompt] 已加载：{}（{} 字）", path, text.length());
            return normalize(text);
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词失败：" + path, e);
        }
    }
}
