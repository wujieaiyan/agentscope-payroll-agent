package io.agentscope.examples.payroll.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 非薪酬兜底分桶规则：classpath 基线 {@code router/fallback-buckets.json} + 可选外部文件覆盖。
 *
 * <p>规则只在模型路由未生效时使用，不能依赖外部服务；因此表随包发布，外部文件仅作为
 * 运维调词入口（{@code payroll.router.fallback.rules-file}），按 mtime 热更新，解析失败
 * 时保留上一版，绝不因为规则文件坏了把兜底变成「无规则」。
 *
 * <p>触发词分两类：纯 ASCII 词按词边界匹配（{@code which} 不算 {@code hi}，
 * {@code javascript} 不算 {@code java}），其余按子串匹配。命中数相同时按桶的
 * {@code priority} 决胜，让具体域（视频/代码）压过泛创作、闲聊垫底。
 */
public final class FallbackRoutingRules {

    /** 兜底结果计数：bucket=规则桶名，另含 preferred / none / no_candidate 三个固定值。 */
    public static final String METRIC_FALLBACK = "payroll.router.fallback.hits";

    private static final Logger log = LoggerFactory.getLogger(FallbackRoutingRules.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Object LOCK = new Object();
    private static final String RESOURCE = "router/fallback-buckets.json";
    private static final Pattern ASCII_WORD = Pattern.compile("[a-z0-9]+");

    private static volatile List<Bucket> baseline;
    private static volatile List<Bucket> override;
    private static volatile Path overridePath;
    private static volatile long overrideMtime;

    private FallbackRoutingRules() {
    }

    /**
     * 启动装配：外部规则文件优先；非空时按 mtime 检查热更新。
     *
     * @param file 外部规则路径；空串表示只用 classpath 基线
     */
    public static void configure(String file) {
        synchronized (LOCK) {
            override = null;
            overridePath = null;
            overrideMtime = 0L;
            if (file == null || file.isBlank()) {
                log.info("[兜底分桶] 使用 classpath 基线：{}", RESOURCE);
                return;
            }
            Path path = Path.of(file.trim());
            List<Bucket> loaded = loadFile(path);
            if (loaded == null) {
                log.warn("[兜底分桶] 外部规则不可用，继续使用 classpath 基线：{}", path);
                return;
            }
            override = loaded;
            overridePath = path;
            overrideMtime = mtime(path);
            log.info("[兜底分桶] 已加载外部规则：{}（{} 桶）", path, loaded.size());
        }
    }

    static List<Bucket> current() {
        Path path = overridePath;
        if (path != null && mtime(path) != overrideMtime) {
            synchronized (LOCK) {
                if (path.equals(overridePath)) {
                    long latest = mtime(path);
                    if (latest != overrideMtime) {
                        List<Bucket> reloaded = loadFile(path);
                        overrideMtime = latest;
                        if (reloaded == null) {
                            log.warn("[兜底分桶] 外部规则热更新失败，保留上一版：{}", path);
                        } else {
                            override = reloaded;
                            log.info("[兜底分桶] 外部规则已热更新：{}（{} 桶）", path, reloaded.size());
                        }
                    }
                }
            }
        }
        List<Bucket> external = override;
        return external != null ? external : baseline();
    }

    static void recordOutcome(String bucket) {
        Metrics.counter(METRIC_FALLBACK, "bucket", bucket).increment();
    }

    private static List<Bucket> baseline() {
        List<Bucket> loaded = baseline;
        if (loaded != null) {
            return loaded;
        }
        synchronized (LOCK) {
            if (baseline == null) {
                baseline = loadClasspath();
            }
            return baseline;
        }
    }

    private static List<Bucket> loadClasspath() {
        try (InputStream in =
                FallbackRoutingRules.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("兜底分桶规则缺失：" + RESOURCE);
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("读取兜底分桶规则失败：" + RESOURCE, e);
        }
    }

    private static List<Bucket> loadFile(Path path) {
        try {
            return parse(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException e) {
            log.warn("[兜底分桶] 解析失败：{}：{}", path, e.getMessage());
            return null;
        }
    }

    static List<Bucket> parse(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("不是合法 JSON：" + e.getMessage(), e);
        }
        JsonNode nodes = root == null ? null : root.get("buckets");
        if (nodes == null || !nodes.isArray() || nodes.isEmpty()) {
            throw new IllegalArgumentException("buckets 缺失或为空");
        }
        List<Bucket> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonNode node : nodes) {
            String name = node.path("name").asText("").trim();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("桶缺少 name");
            }
            if (!names.add(name)) {
                throw new IllegalArgumentException("桶名重复：" + name);
            }
            List<Trigger> triggers = new ArrayList<>();
            for (JsonNode item : node.path("triggers")) {
                String raw = item.asText("").trim();
                if (raw.isEmpty()) {
                    throw new IllegalArgumentException("桶 " + name + " 存在空触发词");
                }
                triggers.add(Trigger.of(raw));
            }
            List<String> domains = new ArrayList<>();
            for (JsonNode item : node.path("domains")) {
                String raw = item.asText("").trim();
                if (!raw.isEmpty()) {
                    domains.add(raw.toLowerCase(Locale.ROOT));
                }
            }
            if (triggers.isEmpty() || domains.isEmpty()) {
                throw new IllegalArgumentException("桶 " + name + " 缺少 triggers 或 domains");
            }
            result.add(
                    new Bucket(
                            name,
                            node.path("priority").asInt(0),
                            List.copyOf(triggers),
                            List.copyOf(domains)));
        }
        return List.copyOf(result);
    }

    private static long mtime(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return -1L;
        }
    }

    /** 单个触发词；ASCII 词要求整词命中，中文词按子串命中。 */
    public record Trigger(String text, Pattern ascii) {

        static Trigger of(String raw) {
            String text = raw.toLowerCase(Locale.ROOT);
            Pattern ascii =
                    ASCII_WORD.matcher(text).matches()
                            ? Pattern.compile(
                                    "(?<![a-z0-9])" + Pattern.quote(text) + "(?![a-z0-9])")
                            : null;
            return new Trigger(text, ascii);
        }

        boolean matches(String lowerQuestion) {
            return ascii == null
                    ? lowerQuestion.contains(text)
                    : ascii.matcher(lowerQuestion).find();
        }
    }

    /** 分桶：问题特征词 → 候选智能体的领域特征词。 */
    public record Bucket(
            String name, int priority, List<Trigger> triggers, List<String> domains) {

        public int hits(String lowerQuestion) {
            int count = 0;
            for (Trigger trigger : triggers) {
                if (trigger.matches(lowerQuestion)) {
                    count++;
                }
            }
            return count;
        }
    }
}
