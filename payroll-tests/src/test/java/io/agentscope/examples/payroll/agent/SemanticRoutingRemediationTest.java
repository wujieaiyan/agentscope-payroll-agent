package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.domain.ChatRouting;
import io.agentscope.examples.payroll.memory.EmbeddingCircuitBreaker;
import io.agentscope.examples.payroll.memory.EmbeddingClient;
import io.agentscope.examples.payroll.router.KbRoutePlanner;
import io.agentscope.examples.payroll.router.RouteDecision;
import io.agentscope.examples.payroll.support.JsonSupport;
import io.micrometer.core.instrument.Metrics;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 语义路由整改（S0–S5）离线验证：指纹、collapse 对拍、阈值、生命周期、影子事件与快照兼容。 */
class SemanticRoutingRemediationTest {

    private static final RouteIntentSeeds.Catalog CATALOG = RouteIntentSeeds.loadClasspath();
    private static final String DIGEST = "sha256:0123456789abcdef";
    private static final String FINGERPRINT = "abcdef0123456789";

    @Test
    @DisplayName("S1：指纹只由内容/标签/维度/打分脚本决定，人可读 version 不参与")
    void fingerprintIgnoresVersionAndTracksContent() {
        String base = CATALOG.fingerprint(1024, RouteIntentSeeds.SCORE_VERSION);
        assertEquals(base, CATALOG.fingerprint(1024, RouteIntentSeeds.SCORE_VERSION));
        RouteIntentSeeds.Catalog renamed =
                new RouteIntentSeeds.Catalog("v2", CATALOG.labels(), CATALOG.samples());
        assertEquals(base, renamed.fingerprint(1024, RouteIntentSeeds.SCORE_VERSION));

        assertFalse(base.equals(CATALOG.fingerprint(768, RouteIntentSeeds.SCORE_VERSION)));
        assertFalse(base.equals(CATALOG.fingerprint(1024, "cosine+1.0/v2")));
        List<RouteIntentSeeds.Sample> changed = new ArrayList<>(CATALOG.samples());
        changed.add(new RouteIntentSeeds.Sample(SemanticRouteClassifier.LABEL_OTHER, "新的负例"));
        RouteIntentSeeds.Catalog mutated =
                new RouteIntentSeeds.Catalog("v1", CATALOG.labels(), changed);
        assertFalse(base.equals(mutated.fingerprint(1024, RouteIntentSeeds.SCORE_VERSION)));
    }

    @Test
    @DisplayName("S1：索引名按 维度-模型digest-种子指纹 生成，固定名仅作覆盖")
    void indexNameUsesFingerprintAndHonoursOverride() {
        String generated = RouteIntentStore.indexName(1024, DIGEST, FINGERPRINT, "");
        assertTrue(generated.startsWith("payroll-route-intents-1024-"));
        assertTrue(generated.contains("01234567"));
        assertTrue(generated.contains(FINGERPRINT.substring(0, 8)));
        assertEquals("legacy-index", RouteIntentStore.indexName(1024, DIGEST, FINGERPRINT, "legacy-index"));
        assertEquals("unknown", RouteIntentStore.shortHash("sha256:", "unknown"));
    }

    @Test
    @DisplayName("S1：同指纹重放不重建，条数不符才写一次")
    void bootstrapIsIdempotentPerFingerprint() {
        FakeIndex index = new FakeIndex();
        FakeEmbedding embeddings = new FakeEmbedding();
        SemanticRouteClassifier.bootstrap(index, embeddings, CATALOG, FINGERPRINT, "m1");
        assertEquals(1, index.replaceCalls);
        SemanticRouteClassifier.bootstrap(index, embeddings, CATALOG, FINGERPRINT, "m1");
        assertEquals(1, index.replaceCalls);
        index.clear();
        SemanticRouteClassifier.bootstrap(index, embeddings, CATALOG, FINGERPRINT, "m1");
        assertEquals(2, index.replaceCalls);
    }

    @Test
    @DisplayName("S2：collapse 与全量打分得到完全一致的 label/score/margin")
    void collapseMatchesFullScoring() {
        FakeIndex index = new FakeIndex();
        FakeEmbedding embeddings = new FakeEmbedding();
        SemanticRouteClassifier collapse =
                SemanticRouteClassifier.create(
                        settings(SemanticRouteSettings.TOP_MODE_COLLAPSE),
                        CATALOG,
                        embeddings,
                        index,
                        new EmbeddingCircuitBreaker(3, 60, 30),
                        DIGEST,
                        FINGERPRINT,
                        null);
        SemanticRouteClassifier full =
                SemanticRouteClassifier.create(
                        settings(SemanticRouteSettings.TOP_MODE_FULL),
                        CATALOG,
                        embeddings,
                        index,
                        new EmbeddingCircuitBreaker(3, 60, 30),
                        DIGEST,
                        FINGERPRINT,
                        null);
        SemanticRouteClassifier.Decision left = collapse.classify("年假有几天");
        SemanticRouteClassifier.Decision right = full.classify("年假有几天");
        assertEquals(left.label(), right.label());
        assertEquals(left.score(), right.score(), 1e-9);
        assertEquals(left.margin(), right.margin(), 1e-9);
        assertTrue(left.confident());
    }

    @Test
    @DisplayName("S2/S5：标签阈值覆盖全局阈值，低分差判为低置信")
    void perLabelThresholdsAndMarginApply() {
        SemanticThresholds thresholds =
                new SemanticThresholds(
                        DIGEST,
                        1024,
                        FINGERPRINT,
                        "2026-12-01.1",
                        "cosine",
                        Map.of(SemanticRouteClassifier.LABEL_KB_READ, 0.95),
                        0.05);
        FakeIndex index = new FakeIndex();
        SemanticRouteClassifier classifier =
                SemanticRouteClassifier.create(
                        settings(SemanticRouteSettings.TOP_MODE_COLLAPSE),
                        CATALOG,
                        new FakeEmbedding(),
                        index,
                        new EmbeddingCircuitBreaker(3, 60, 30),
                        DIGEST,
                        FINGERPRINT,
                        thresholds);
        SemanticRouteClassifier.Decision decision = classifier.classify("年假有几天");
        assertFalse(decision.confident());
        assertEquals(SemanticRouteClassifier.REASON_LOW_CONFIDENCE, decision.reasonCode());
        assertEquals("2026-12-01.1", decision.thresholdVersion());
        assertEquals(FINGERPRINT, decision.seedFingerprint());
    }

    @Test
    @DisplayName("S5：阈值文件绑定信息不匹配时拒绝套用")
    void thresholdsBindingMismatchFailsFast() {
        SemanticThresholds thresholds =
                new SemanticThresholds(
                        "sha256:ffff", 1024, "ffffffffffffffff", "v1", "cosine", Map.of(), 0.05);
        assertThrows(
                IllegalStateException.class,
                () -> thresholds.validate(DIGEST, 1024, FINGERPRINT));
        assertThrows(
                IllegalStateException.class,
                () -> thresholds.validate("sha256:ffff", 768, "ffffffffffffffff"));
    }

    @Test
    @DisplayName("S5：阈值文件解析校验字段范围")
    void thresholdsParsingRejectsIllegalValues() {
        String json =
                "{\"model_digest\":\"sha256:a\",\"dim\":1024,\"seed_fingerprint\":\"f\","
                        + "\"thresholds\":{\"kb_read\":1.2},\"margin\":0.05}";
        assertThrows(
                IllegalArgumentException.class,
                () -> SemanticThresholds.parse(stream(json)));
        String noMargin = "{\"thresholds\":{\"kb_read\":0.5}}";
        assertThrows(
                IllegalArgumentException.class,
                () -> SemanticThresholds.parse(stream(noMargin)));
    }

    @Test
    @DisplayName("S5：配置越界在构造期 fail-fast，不再静默回退")
    void settingsFailFastOnIllegalValues() {
        assertThrows(IllegalArgumentException.class, () -> settings(0.0, 0.05, "collapse"));
        assertThrows(IllegalArgumentException.class, () -> settings(1.0, 0.05, "collapse"));
        assertThrows(IllegalArgumentException.class, () -> settings(0.5, -0.1, "collapse"));
        assertThrows(IllegalArgumentException.class, () -> settings(0.5, 0.05, "top2"));
    }

    @Test
    @DisplayName("S4：启动失败进入 DEGRADED，恢复后一次探测回到 READY")
    void lifecycleRecoversAfterDegraded() {
        AtomicBoolean healthy = new AtomicBoolean(false);
        FakeIndex index = new FakeIndex();
        FakeEmbedding embeddings = new FakeEmbedding();
        SemanticRouteLifecycle lifecycle =
                new SemanticRouteLifecycle(
                        () ->
                                healthy.get()
                                        ? readyClassifier(index, embeddings)
                                        : SemanticRouteClassifier.disabled(
                                                "ES 不可达",
                                                SemanticRouteClassifier.REASON_ES_UNAVAILABLE),
                        true,
                        60_000);
        try {
            assertEquals(SemanticRouteLifecycle.State.DEGRADED, lifecycle.state());
            assertFalse(lifecycle.ready());
            assertFalse(lifecycle.classify("年假有几天").confident());

            healthy.set(true);
            assertTrue(lifecycle.probeOnce());
            assertEquals(SemanticRouteLifecycle.State.READY, lifecycle.state());
            assertTrue(lifecycle.classify("年假有几天").confident());
        } finally {
            lifecycle.close();
        }
    }

    @Test
    @DisplayName("S4：auto-recover=false 保持一次性判定，不进入 DEGRADED")
    void lifecycleWithoutAutoRecoverStaysDisabled() {
        SemanticRouteLifecycle lifecycle =
                new SemanticRouteLifecycle(
                        () -> SemanticRouteClassifier.disabled("ES 不可达", SemanticRouteClassifier.REASON_ES_UNAVAILABLE),
                        false,
                        60_000);
        try {
            assertEquals(SemanticRouteLifecycle.State.DISABLED, lifecycle.state());
            assertFalse(lifecycle.ready());
            assertFalse(lifecycle.probeOnce());
        } finally {
            lifecycle.close();
        }
    }

    @Test
    @DisplayName("S4：阈值绑定不匹配属永久失败，不进入自动探测")
    void lifecycleTreatsThresholdMismatchAsPermanent() {
        SemanticRouteLifecycle lifecycle =
                new SemanticRouteLifecycle(
                        () ->
                                SemanticRouteClassifier.disabled(
                                        "阈值文件绑定不匹配",
                                        SemanticRouteClassifier.REASON_THRESHOLDS_MISMATCH),
                        true,
                        60_000);
        try {
            assertEquals(SemanticRouteLifecycle.State.DISABLED, lifecycle.state());
            assertFalse(lifecycle.ready());
            assertEquals(
                    SemanticRouteClassifier.REASON_THRESHOLDS_MISMATCH, lifecycle.lastReason());
        } finally {
            lifecycle.close();
        }
    }

    @Test
    @DisplayName("S4：并发触发重建只执行一次，旧实例在重建期间继续服务")
    void lifecycleRebuildIsSingleFlight() throws Exception {
        AtomicInteger builds = new AtomicInteger();
        FakeIndex first = new FakeIndex();
        FakeEmbedding embeddings = new FakeEmbedding();
        SemanticRouteLifecycle lifecycle =
                new SemanticRouteLifecycle(
                        () -> {
                            int round = builds.incrementAndGet();
                            if (round > 1) {
                                sleep(120);
                            }
                            return readyClassifier(round == 1 ? first : new FakeIndex(), embeddings);
                        },
                        true,
                        60_000);
        try {
            assertEquals(1, builds.get());
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Thread thread =
                        new Thread(
                                () -> {
                                    try {
                                        start.await(2, TimeUnit.SECONDS);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        return;
                                    }
                                    lifecycle.probeOnce();
                                });
                thread.start();
                threads.add(thread);
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join(3_000L);
            }
            assertEquals(2, builds.get());
            assertTrue(lifecycle.ready());
            assertEquals(1, first.closeCalls);
            lifecycle.close();
            assertEquals(1, first.closeCalls);
        } finally {
            lifecycle.close();
        }
    }

    @Test
    @DisplayName("S0：影子事件按固定 schema 落盘、去重且不含原文")
    void shadowRecorderWritesSchemaWithoutRawText(@TempDir Path dir) throws Exception {
        SemanticShadowRecorder recorder =
                SemanticShadowRecorder.start(dir, 1.0, "test-salt", 30);
        String question = "请把工资条上的银行卡号改成 6222";
        SemanticShadowRecorder.ShadowEvent event =
                new SemanticShadowRecorder.ShadowEvent(
                        "req-1",
                        question,
                        new SemanticShadowRecorder.L0("NONE", false),
                        new SemanticShadowRecorder.Semantic("kb_read", 0.82, 0.2, true, "ok"),
                        new SemanticShadowRecorder.Layer(false, "none", "router"),
                        new SemanticShadowRecorder.Layer(true, "read", "semantic"),
                        new SemanticShadowRecorder.Env(FINGERPRINT, DIGEST, "v1"),
                        37L);
        assertTrue(recorder.record(event));
        assertFalse(recorder.record(event));
        recorder.close();

        List<String> lines;
        try (Stream<Path> files = Files.list(dir)) {
            Path file = files.filter(path -> path.toString().endsWith(".jsonl")).findFirst().orElseThrow();
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        }
        assertEquals(1, lines.size());
        assertFalse(lines.get(0).contains(question));
        Map<String, Object> root = new ObjectMapper().readValue(lines.get(0), Map.class);
        assertEquals(
                List.of("request_id", "ts", "question_hash", "l0", "semantic", "l2", "final", "env"),
                new ArrayList<>(root.keySet()));
        assertEquals(37, ((Map<?, ?>) root.get("final")).get("latency_ms"));
        assertEquals(FINGERPRINT, ((Map<?, ?>) root.get("env")).get("seed_fingerprint"));
    }

    @Test
    @DisplayName("S0：确定性采样偏差在 ±2% 内")
    void shadowSamplingStaysWithinTolerance(@TempDir Path dir) {
        SemanticShadowRecorder recorder =
                SemanticShadowRecorder.start(dir, 0.1, "sample-salt", 30);
        int sampled = 0;
        for (int i = 0; i < 2_000; i++) {
            if (recorder.record(simpleEvent("req-" + i))) {
                sampled++;
            }
        }
        recorder.close();
        double ratio = sampled / 2_000D;
        assertTrue(ratio >= 0.08 && ratio <= 0.12, "采样率偏差过大：" + ratio);
    }

    @Test
    @DisplayName("S0：影子模式下语义结果被旁路，合并决策与未启用语义完全一致")
    void shadowPlanMatchesDisabledSemantic() {
        KbRoutingPolicy.Result l0 =
                new KbRoutingPolicy.Result(
                        KbRoutingPolicy.Decision.NONE, KbRoutingPolicy.Source.DISABLED, false);
        SemanticRouteClassifier.Decision admin =
                new SemanticRouteClassifier.Decision(
                        true, SemanticRouteClassifier.LABEL_KB_ADMIN, 0.93, 0.31, "");
        SemanticRouteClassifier.Decision read =
                new SemanticRouteClassifier.Decision(
                        true, SemanticRouteClassifier.LABEL_KB_READ, 0.88, 0.22, "");

        KbRoutePlanner.Plan disabled = KbRoutePlanner.plan(false, l0, null, (RouteDecision) null);
        assertEquals(disabled, KbRoutePlanner.plan(false, l0, admin, true, null));
        assertEquals(disabled, KbRoutePlanner.plan(false, l0, read, true, null));

        KbRoutePlanner.Plan live = KbRoutePlanner.plan(false, l0, admin, false, null);
        assertEquals(false, live.need());
        assertEquals(RouteDecision.KB_ADMIN, live.kind());
    }

    @Test
    @DisplayName("S0：confident/低置信/异常三类计数与滚动不可用率")
    void metricsRecordOutcomeAndUnavailableRatio() {
        SemanticRouteMetrics.resetWindow();
        SemanticRouteMetrics.record(
                new SemanticRouteClassifier.Decision(true, "kb_read", 0.9, 0.3, ""), 5);
        SemanticRouteMetrics.record(
                new SemanticRouteClassifier.Decision(false, "kb_read", 0.4, 0.01, "低置信"), 4);
        SemanticRouteMetrics.record(
                SemanticRouteClassifier.Decision.unavailable("嵌入失败"), 3);
        assertEquals(1D / 3D, SemanticRouteMetrics.unavailableRatio(), 1e-9);
        assertNotNull(
                Metrics.globalRegistry
                        .get(SemanticRouteMetrics.ATTEMPTS)
                        .tag("outcome", "confident")
                        .tag("label", "kb_read")
                        .counter());
        assertNotNull(
                Metrics.globalRegistry
                        .get(SemanticRouteMetrics.ATTEMPTS)
                        .tag("outcome", "unavailable")
                        .tag("label", SemanticRouteClassifier.LABEL_UNAVAILABLE)
                        .counter());
    }

    @Test
    @DisplayName("S5：旧 routing_json 缺 semantic 字段仍可读，新快照可往返")
    void chatRoutingSnapshotIsBackwardCompatible() {
        String legacy =
                "{\"need\":true,\"kind\":\"read\",\"source\":\"router\",\"scope\":\"all\","
                        + "\"reroute\":false}";
        ChatRouting.Kb old = JsonSupport.fromJson(legacy, ChatRouting.Kb.class);
        assertNull(old.semantic());
        assertTrue(old.need());

        ChatRouting.Kb current =
                new ChatRouting.Kb(
                        true,
                        "read",
                        "semantic",
                        "all",
                        false,
                        null,
                        new ChatRouting.Kb.Semantic(
                                "semantic", "kb_read", 0.81, 0.2, true, "ok", FINGERPRINT, DIGEST, "v1"));
        ChatRouting.Kb parsed =
                JsonSupport.fromJson(JsonSupport.toJson(current), ChatRouting.Kb.class);
        assertEquals("kb_read", parsed.semantic().label());
        assertEquals(FINGERPRINT, parsed.semantic().seedFingerprint());
    }

    @Test
    @DisplayName("S1/S4：不同指纹可共存，关闭一个实例不影响另一个")
    void dualFingerprintCoexist() {
        FakeIndex indexA = new FakeIndex();
        FakeIndex indexB = new FakeIndex();
        SemanticRouteLifecycle a =
                new SemanticRouteLifecycle(
                        () -> readyClassifier(indexA, new FakeEmbedding(), "aaaaaaaaaaaaaaaa"),
                        true,
                        60_000);
        SemanticRouteLifecycle b =
                new SemanticRouteLifecycle(
                        () -> readyClassifier(indexB, new FakeEmbedding(), "bbbbbbbbbbbbbbbb"),
                        true,
                        60_000);
        try {
            assertTrue(a.ready());
            assertTrue(b.ready());
            assertEquals("aaaaaaaaaaaaaaaa", a.classify("年假有几天").seedFingerprint());
            assertEquals("bbbbbbbbbbbbbbbb", b.classify("年假有几天").seedFingerprint());
            a.close();
            assertTrue(b.ready());
            assertEquals(1, indexA.closeCalls);
            assertEquals(0, indexB.closeCalls);
        } finally {
            a.close();
            b.close();
        }
    }

    private static SemanticRouteClassifier readyClassifier(
            RouteIntentIndex index, EmbeddingClient embeddings) {
        return readyClassifier(index, embeddings, FINGERPRINT);
    }

    private static SemanticRouteClassifier readyClassifier(
            RouteIntentIndex index, EmbeddingClient embeddings, String fingerprint) {
        return SemanticRouteClassifier.create(
                settings(SemanticRouteSettings.TOP_MODE_COLLAPSE),
                CATALOG,
                embeddings,
                index,
                new EmbeddingCircuitBreaker(3, 60, 30),
                DIGEST,
                fingerprint,
                null);
    }

    private static SemanticRouteSettings settings(String topMode) {
        return settings(0.5, 0.05, topMode);
    }

    private static SemanticRouteSettings settings(double minScore, double margin, String topMode) {
        return new SemanticRouteSettings(
                true,
                minScore,
                margin,
                "",
                150,
                60,
                "http://localhost:9200",
                "",
                "",
                "http://localhost:11434",
                "qwen3-embedding:0.6b",
                1024,
                topMode,
                false,
                0.1,
                "",
                "",
                30,
                true,
                30_000);
    }

    private static SemanticShadowRecorder.ShadowEvent simpleEvent(String id) {
        return new SemanticShadowRecorder.ShadowEvent(
                id,
                "年假几天",
                new SemanticShadowRecorder.L0("NONE", false),
                new SemanticShadowRecorder.Semantic("kb_read", 0.8, 0.2, true, "ok"),
                new SemanticShadowRecorder.Layer(false, "none", "router"),
                new SemanticShadowRecorder.Layer(true, "read", "semantic"),
                new SemanticShadowRecorder.Env(FINGERPRINT, DIGEST, "v1"),
                10L);
    }

    private static ByteArrayInputStream stream(String json) {
        return new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class FakeEmbedding implements EmbeddingClient {

        @Override
        public float[] embed(String text) {
            return new float[] {1F, 0F, 0F};
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String ignored : texts) {
                vectors.add(new float[] {1F, 0F, 0F});
            }
            return vectors;
        }

        @Override
        public boolean available() {
            return true;
        }
    }

    private static final class FakeIndex implements RouteIntentIndex {

        private final Map<String, Integer> counts = new LinkedHashMap<>();
        private final List<SemanticRouteClassifier.Hit> hits =
                List.of(
                        new SemanticRouteClassifier.Hit(SemanticRouteClassifier.LABEL_KB_READ, 0.90),
                        new SemanticRouteClassifier.Hit(SemanticRouteClassifier.LABEL_KB_READ, 0.80),
                        new SemanticRouteClassifier.Hit(SemanticRouteClassifier.LABEL_OTHER, 0.70),
                        new SemanticRouteClassifier.Hit(SemanticRouteClassifier.LABEL_KB_ADMIN, 0.60));
        int replaceCalls;
        int closeCalls;

        @Override
        public boolean ping() {
            return true;
        }

        @Override
        public void ensureIndex() {
        }

        @Override
        public long count(String fingerprint, String model) {
            return counts.getOrDefault(fingerprint + "|" + model, 0);
        }

        @Override
        public void replace(
                String fingerprint,
                String model,
                List<RouteIntentSeeds.Sample> samples,
                List<float[]> vectors) {
            replaceCalls++;
            counts.put(fingerprint + "|" + model, samples.size());
        }

        @Override
        public List<SemanticRouteClassifier.Hit> top(
                String fingerprint, String model, float[] vector, int limit) {
            return hits;
        }

        @Override
        public List<SemanticRouteClassifier.Hit> topPerLabel(
                String fingerprint, String model, float[] vector, List<String> labels) {
            Map<String, Double> best = new LinkedHashMap<>();
            for (SemanticRouteClassifier.Hit hit : hits) {
                best.merge(hit.label(), hit.score(), Math::max);
            }
            List<SemanticRouteClassifier.Hit> collapsed = new ArrayList<>();
            best.forEach((label, score) -> collapsed.add(new SemanticRouteClassifier.Hit(label, score)));
            return collapsed;
        }

        void clear() {
            counts.clear();
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }
}
