package io.agentscope.examples.payroll.agent;

import io.agentscope.examples.payroll.support.JsonSupport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 逐轮影子事件记录器：有界队列 + 单线程异步落 JSON 行，默认 10% 确定性采样。
 *
 * <p>事件不落用户原文，只存问题盐化哈希；需要标注时按 {@code request_id} 从受控原文池取。
 * 影子开关不得进入嵌入等待链，队列满时丢弃并计数。
 */
public final class SemanticShadowRecorder implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SemanticShadowRecorder.class);
    private static final int QUEUE_CAPACITY = 1024;
    private static final int SEEN_CAPACITY = 10_000;

    public record L0(String decision, boolean forced) {}

    public record Semantic(
            String label, double score, double margin, boolean confident, String reasonCode) {}

    public record Layer(boolean need, String kind, String source) {}

    public record Env(String seedFingerprint, String modelDigest, String thresholdVersion) {}

    public record ShadowEvent(
            String requestId,
            String question,
            L0 l0,
            Semantic semantic,
            Layer l2,
            Layer finalDecision,
            Env env,
            long latencyMs) {}

    private final Path dir;
    private final double sampleRate;
    private final String salt;
    private final int retentionDays;
    private final boolean active;
    private final BlockingQueue<ShadowEvent> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Map<String, Boolean> seen =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > SEEN_CAPACITY;
                }
            };
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean();
    private final Thread worker;

    private SemanticShadowRecorder(
            Path dir, double sampleRate, String salt, int retentionDays, boolean active) {
        this.dir = dir;
        this.sampleRate = sampleRate;
        this.salt = salt == null || salt.isBlank() ? "payroll-semantic-shadow" : salt;
        this.retentionDays = Math.max(1, retentionDays);
        this.active = active;
        this.worker = active ? newWorker() : null;
        if (worker != null) {
            running.set(true);
            worker.start();
        }
    }

    public static SemanticShadowRecorder disabled() {
        return new SemanticShadowRecorder(null, 0D, "", 30, false);
    }

    public static SemanticShadowRecorder start(
            Path dir, double sampleRate, String salt, int retentionDays) {
        if (dir == null) {
            throw new IllegalArgumentException("影子事件目录不能为空");
        }
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("创建影子事件目录失败：" + e.getMessage(), e);
        }
        return new SemanticShadowRecorder(dir, sampleRate, salt, retentionDays, sampleRate > 0);
    }

    public boolean active() {
        return active;
    }

    public long dropped() {
        return dropped.get();
    }

    public Path directory() {
        return dir;
    }

    /** 采样 + 去重后入队；返回 false 表示本轮未记录（未采样/重复/队列满）。 */
    public boolean record(ShadowEvent event) {
        if (!active || event == null || event.requestId() == null) {
            return false;
        }
        if (!sampled(event.requestId())) {
            return false;
        }
        synchronized (seen) {
            if (seen.putIfAbsent(event.requestId(), Boolean.TRUE) != null) {
                return false;
            }
        }
        if (!queue.offer(event)) {
            dropped.incrementAndGet();
            SemanticRouteMetrics.shadowDropped();
            return false;
        }
        return true;
    }

    private boolean sampled(String requestId) {
        long bucket = Math.floorMod(hash(requestId + "|" + salt), 10_000);
        return bucket < Math.round(sampleRate * 10_000);
    }

    public static String questionHash(String question, String salt) {
        String normalized = question == null ? "" : question.replaceAll("\\s+", " ").trim();
        String digest = sha256((salt == null ? "" : salt) + "|" + normalized);
        return digest.substring(0, 16);
    }

    private Thread newWorker() {
        Thread thread =
                new Thread(
                        () -> {
                            while (running.get() || !queue.isEmpty()) {
                                ShadowEvent event;
                                try {
                                    event = queue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                                if (event != null) {
                                    write(event);
                                }
                            }
                        },
                        "semantic-shadow");
        thread.setDaemon(true);
        return thread;
    }

    private void write(ShadowEvent event) {
        try {
            LocalDate today = LocalDate.now(ZoneId.systemDefault());
            Path file = dir.resolve(today + ".jsonl");
            purgeExpired(today);
            String line = JsonSupport.toJson(toMap(event)) + System.lineSeparator();
            Files.writeString(
                    file,
                    line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            dropped.incrementAndGet();
            SemanticRouteMetrics.shadowDropped();
            log.debug("[知识库][语义][影子] 写入失败：{}", e.getMessage());
        }
    }

    private Map<String, Object> toMap(ShadowEvent event) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("request_id", event.requestId());
        root.put("ts", Instant.now().toString());
        root.put("question_hash", questionHash(event.question(), salt));
        root.put(
                "l0",
                ordered(
                        "decision", event.l0() == null ? "" : event.l0().decision(),
                        "forced", event.l0() != null && event.l0().forced()));
        Map<String, Object> semantic = new LinkedHashMap<>();
        Semantic value = event.semantic();
        semantic.put("label", value == null ? SemanticRouteClassifier.LABEL_UNAVAILABLE : value.label());
        semantic.put("score", value == null ? 0D : value.score());
        semantic.put("margin", value == null ? 0D : value.margin());
        semantic.put("confident", value != null && value.confident());
        semantic.put("reason_code", value == null ? "not_executed" : value.reasonCode());
        root.put("semantic", semantic);
        Layer l2 = event.l2();
        root.put(
                "l2",
                ordered(
                        "need", l2 != null && l2.need(),
                        "kind", l2 == null ? "" : l2.kind(),
                        "source", l2 == null ? "" : l2.source()));
        Map<String, Object> finalDecision = new LinkedHashMap<>();
        Layer fin = event.finalDecision();
        finalDecision.put("need_kb", fin != null && fin.need());
        finalDecision.put("kind", fin == null ? "" : fin.kind());
        finalDecision.put("source", fin == null ? "" : fin.source());
        finalDecision.put("latency_ms", Math.max(0L, event.latencyMs()));
        root.put("final", finalDecision);
        Env env = event.env();
        root.put(
                "env",
                ordered(
                        "seed_fingerprint", env == null ? "" : env.seedFingerprint(),
                        "model_digest", env == null ? "" : env.modelDigest(),
                        "threshold_version", env == null ? "" : env.thresholdVersion()));
        return root;
    }

    private static Map<String, Object> ordered(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return map;
    }

    private void purgeExpired(LocalDate today) {
        LocalDate cutoff = today.minusDays(retentionDays);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.jsonl")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String date = name.substring(0, name.length() - ".jsonl".length());
                try {
                    if (LocalDate.parse(date).isBefore(cutoff)) {
                        Files.deleteIfExists(file);
                    }
                } catch (RuntimeException ignored) {
                    // 非日期文件名不是本组件产物，跳过。
                }
            }
        } catch (IOException e) {
            log.debug("[知识库][语义][影子] 清理过期文件失败：{}", e.getMessage());
        }
    }

    private static long hash(String value) {
        byte[] bytes = sha256(value).getBytes(StandardCharsets.UTF_8);
        long result = 0;
        for (int i = 0; i < 8; i++) {
            result = (result << 8) | (bytes[i] & 0xff);
        }
        return result;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) {
                hex.append(String.format("%02x", item));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    @Override
    public void close() {
        if (worker == null) {
            return;
        }
        running.set(false);
        try {
            worker.join(2_500L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
