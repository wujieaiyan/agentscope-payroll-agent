package io.agentscope.examples.payroll.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L0 知识库词表：classpath 基线 {@code routing/kb-policy.json} + 可选外部文件整份覆盖。
 *
 * <p>只外置可运营的 6 组词表；薪酬与追问词表是安全边界，必须与 Java 常量完全一致，
 * 外部文件无法改动。外部文件按 mtime 热更新，解析或校验失败时保留上一版，绝不把
 * 坏文件当成「空词表」生效。基线缺失或非法属于打包缺陷，启动即失败。
 */
public final class KbLexicon {

    static final String RESOURCE = "routing/kb-policy.json";
    static final String METRIC_RELOAD = "payroll.kb.lexicon.reload";
    static final String METRIC_INFO = "payroll.kb.lexicon.info";
    static final long MAX_BYTES = 64L * 1024L;
    static final long DEFAULT_CHECK_MS = 1000L;

    private static final Logger log = LoggerFactory.getLogger(KbLexicon.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Object LOCK = new Object();
    private static final List<String> LOCKED_SECTIONS =
            List.of("payroll_markers", "follow_up_markers");
    private static final List<String> OPERATIONAL_SECTIONS =
            List.of(
                    "kb_markers",
                    "creative_markers",
                    "kb_explicit_markers",
                    "action_markers",
                    "explicit_markers",
                    "strong_other_markers");
    private static final Set<String> TOP_FIELDS = Set.of("version", "locked", "sections");

    private static volatile Snapshot baseline;
    private static volatile Snapshot external;
    private static volatile Path externalPath;
    private static volatile long externalMtime;
    private static volatile long lastCheckAt;
    private static volatile long checkIntervalMs = DEFAULT_CHECK_MS;

    private KbLexicon() {
    }

    /** 一组词表；不含锁定词表，避免外部配置误改薪酬与追问判定。 */
    public record Snapshot(
            String version,
            String fingerprint,
            List<String> kbMarkers,
            List<String> creativeMarkers,
            List<String> kbExplicitMarkers,
            List<String> actionMarkers,
            List<String> explicitMarkers,
            List<String> strongOtherMarkers) {

        public Snapshot {
            version = version == null ? "" : version;
            fingerprint = fingerprint == null ? "" : fingerprint;
            kbMarkers = immutable(kbMarkers);
            creativeMarkers = immutable(creativeMarkers);
            kbExplicitMarkers = immutable(kbExplicitMarkers);
            actionMarkers = immutable(actionMarkers);
            explicitMarkers = immutable(explicitMarkers);
            strongOtherMarkers = immutable(strongOtherMarkers);
        }

        private static List<String> immutable(List<String> values) {
            return values == null ? List.of() : List.copyOf(values);
        }
    }

    /**
     * 启动装配：加载基线并尝试外部覆盖；空白路径表示只用基线。
     *
     * @param file 外部规则路径；空串表示只用 classpath 基线
     * @param checkMs 热更新 mtime 检查间隔，≤0 回落 1000ms
     */
    public static void configure(String file, long checkMs) {
        checkIntervalMs = checkMs <= 0 ? DEFAULT_CHECK_MS : checkMs;
        Snapshot base = baseline();
        synchronized (LOCK) {
            external = null;
            externalPath = null;
            externalMtime = 0L;
            lastCheckAt = 0L;
            if (file == null || file.isBlank()) {
                publish(base, "baseline");
                return;
            }
            Path path = Path.of(file.trim());
            if (!Files.isRegularFile(path)) {
                log.warn("[知识库][词典] 外部文件不存在，使用 classpath 基线：{}", path);
                Metrics.counter(METRIC_RELOAD, "result", "missing").increment();
                publish(base, "baseline");
                return;
            }
            Snapshot loaded = loadFile(path);
            if (loaded == null) {
                log.error("[知识库][词典] 外部文件不可用，保留基线：{}", path);
                Metrics.counter(METRIC_RELOAD, "result", "invalid").increment();
                publish(base, "baseline");
                return;
            }
            external = loaded;
            externalPath = path;
            externalMtime = mtime(path);
            warnWorldWritable(path);
            publish(loaded, "file");
        }
    }

    /** 每轮取一次；热更新只在 mtime 变化且超过检查间隔时发生。 */
    public static Snapshot snapshot() {
        Snapshot base = baseline();
        if (external == null) {
            return base;
        }
        maybeReload();
        Snapshot current = external;
        return current == null ? base : current;
    }

    /** 测试辅助：忽略间隔限制，立即按 mtime 复查一次。 */
    static void reloadNow() {
        lastCheckAt = 0L;
        maybeReload();
    }

    static Snapshot baseline() {
        Snapshot loaded = baseline;
        if (loaded != null) {
            return loaded;
        }
        synchronized (LOCK) {
            if (baseline == null) {
                baseline = loadBaseline();
            }
            return baseline;
        }
    }

    static Snapshot parse(String json, boolean baselineMode) {
        JsonNode root = readTree(json);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("根节点必须是对象");
        }
        root.fieldNames()
                .forEachRemaining(
                        field -> {
                            if (!TOP_FIELDS.contains(field)) {
                                throw new IllegalArgumentException("未知顶层字段：" + field);
                            }
                        });
        String version = root.path("version").asText("").trim();
        if (baselineMode && version.isEmpty()) {
            throw new IllegalArgumentException("基线缺少 version");
        }
        List<String> locked = strings(root.get("locked"), "locked");
        if (!locked.equals(LOCKED_SECTIONS)) {
            throw new IllegalArgumentException(
                    "locked 必须为 " + LOCKED_SECTIONS + "，实际 " + locked);
        }
        JsonNode sections = root.get("sections");
        if (sections == null || !sections.isObject()) {
            throw new IllegalArgumentException("sections 缺失或不是对象");
        }
        sections.fieldNames()
                .forEachRemaining(
                        field -> {
                            if (!LOCKED_SECTIONS.contains(field)
                                    && !OPERATIONAL_SECTIONS.contains(field)) {
                                throw new IllegalArgumentException("未知词表组：" + field);
                            }
                        });
        List<String> payroll = normalized(sections.get("payroll_markers"), "payroll_markers");
        if (payroll == null && baselineMode) {
            throw new IllegalArgumentException("基线缺少 payroll_markers");
        }
        if (payroll != null && !payroll.equals(KbChatIntent.payrollMarkers())) {
            throw new IllegalArgumentException("payroll_markers 与代码常量不一致，禁止外部覆盖");
        }
        List<String> followUp = normalized(sections.get("follow_up_markers"), "follow_up_markers");
        if (followUp == null && baselineMode) {
            throw new IllegalArgumentException("基线缺少 follow_up_markers");
        }
        if (followUp != null && !followUp.equals(KbRoutingPolicy.followUpMarkers())) {
            throw new IllegalArgumentException("follow_up_markers 与代码常量不一致，禁止外部覆盖");
        }
        List<List<String>> operational = new ArrayList<>(OPERATIONAL_SECTIONS.size());
        for (String name : OPERATIONAL_SECTIONS) {
            operational.add(normalizedRequired(sections.get(name), name));
        }
        String fingerprint = fingerprint(operational);
        return new Snapshot(
                version.isEmpty() ? "external" : version,
                fingerprint,
                operational.get(0),
                operational.get(1),
                operational.get(2),
                operational.get(3),
                operational.get(4),
                operational.get(5));
    }

    private static Snapshot loadBaseline() {
        try (InputStream in = KbLexicon.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("知识库词表基线缺失：" + RESOURCE);
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8), true);
        } catch (IOException e) {
            throw new IllegalStateException("读取知识库词表基线失败：" + RESOURCE, e);
        }
    }

    private static Snapshot loadFile(Path path) {
        try {
            long size = Files.size(path);
            if (size > MAX_BYTES) {
                log.error("[知识库][词典] 外部文件超过 {} 字节上限：{}", MAX_BYTES, size);
                return null;
            }
            byte[] bytes = Files.readAllBytes(path);
            if (bytes.length > MAX_BYTES) {
                log.error("[知识库][词典] 外部文件超过 {} 字节上限：{}", MAX_BYTES, bytes.length);
                return null;
            }
            return parse(new String(bytes, StandardCharsets.UTF_8), false);
        } catch (IOException | IllegalArgumentException e) {
            log.error("[知识库][词典] 外部文件解析/校验失败：{}：{}", path, e.getMessage());
            return null;
        }
    }

    private static void maybeReload() {
        Path path = externalPath;
        if (path == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCheckAt < checkIntervalMs) {
            return;
        }
        lastCheckAt = now;
        if (mtime(path) == externalMtime) {
            return;
        }
        synchronized (LOCK) {
            if (!path.equals(externalPath)) {
                return;
            }
            long latest = mtime(path);
            if (latest == externalMtime) {
                return;
            }
            externalMtime = latest;
            Snapshot loaded = loadFile(path);
            if (loaded == null) {
                log.error("[知识库][词典] 外部文件不可用，保留上一版：{}", path);
                Metrics.counter(METRIC_RELOAD, "result", "invalid").increment();
                return;
            }
            external = loaded;
            publish(loaded, "file");
        }
    }

    private static JsonNode readTree(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("不是合法 JSON：" + e.getMessage(), e);
        }
    }

    private static List<String> strings(JsonNode node, String name) {
        if (node == null || !node.isArray()) {
            throw new IllegalArgumentException(name + " 缺失或不是数组");
        }
        List<String> values = new ArrayList<>();
        node.forEach(item -> values.add(item.asText("")));
        return List.copyOf(values);
    }

    /** 锁定词表可省略；出现时逐项比较，不做大小写宽松匹配。 */
    private static List<String> normalized(JsonNode node, String name) {
        if (node == null) {
            return null;
        }
        return normalizedRequired(node, name);
    }

    private static List<String> normalizedRequired(JsonNode node, String name) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new IllegalArgumentException(name + " 缺失或为空");
        }
        List<String> values = new ArrayList<>(node.size());
        Set<String> seen = new HashSet<>();
        for (JsonNode item : node) {
            String value = item.asText("").trim().toLowerCase(Locale.ROOT);
            if (value.isEmpty()) {
                throw new IllegalArgumentException(name + " 含空项");
            }
            if (!seen.add(value)) {
                throw new IllegalArgumentException(name + " 含重复项：" + value);
            }
            values.add(value);
        }
        return List.copyOf(values);
    }

    private static String fingerprint(List<List<String>> operational) {
        StringBuilder canonical = new StringBuilder();
        for (int i = 0; i < OPERATIONAL_SECTIONS.size(); i++) {
            canonical
                    .append(OPERATIONAL_SECTIONS.get(i))
                    .append('=')
                    .append(String.join("\u0001", operational.get(i)))
                    .append('\n');
        }
        return sha256Hex(canonical.toString()).substring(0, 12);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }

    private static long mtime(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return -1L;
        }
    }

    private static void warnWorldWritable(Path path) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            if (permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                log.warn("[知识库][词典] 外部文件对所有用户可写，建议收紧权限：{}", path);
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            // 平台不支持 POSIX 权限时不阻断加载。
        }
    }

    private static void publish(Snapshot snapshot, String source) {
        log.info(
                "[知识库][词典] 已加载：source={}，version={}，fingerprint={}",
                source,
                snapshot.version(),
                snapshot.fingerprint());
        Metrics.gauge(
                METRIC_INFO,
                Tags.of("version", snapshot.version(), "fingerprint", snapshot.fingerprint()),
                1.0D);
        Metrics.counter(METRIC_RELOAD, "result", "ok").increment();
    }
}
