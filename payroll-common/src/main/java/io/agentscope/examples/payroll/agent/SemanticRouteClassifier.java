package io.agentscope.examples.payroll.agent;

import io.agentscope.examples.payroll.memory.EmbeddingCircuitBreaker;
import io.agentscope.examples.payroll.memory.EmbeddingClient;
import io.agentscope.examples.payroll.memory.OllamaEmbeddingClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L1 语义路由：把非薪酬问题映射为 kb_read / kb_admin / other，仅决定要不要检索，不改写目标智能体。
 *
 * <p>薪酬问题不进入本类（L0 一票终止）；种子索引按内容指纹（种子内容 + 标签 + 维度 + 打分脚本）与
 * 模型 digest 隔离，自举是幂等覆盖。嵌入或 ES 任一异常、超时、低置信都回退 L2 模型路由，绝不阻断对话。
 */
public final class SemanticRouteClassifier implements RouteIntentClassifier, AutoCloseable {

    public static final String LABEL_KB_READ = "kb_read";
    public static final String LABEL_KB_ADMIN = "kb_admin";
    public static final String LABEL_OTHER = "other";
    public static final String LABEL_UNAVAILABLE = "unavailable";
    public static final String SOURCE_SEMANTIC = "semantic";

    public static final String REASON_OK = "ok";
    public static final String REASON_LOW_CONFIDENCE = "low_confidence";
    public static final String REASON_NO_HITS = "no_hits";
    public static final String REASON_BLANK = "blank";
    public static final String REASON_BREAKER_OPEN = "breaker_open";
    public static final String REASON_EMBEDDING_FAILED = "embedding_failed";
    public static final String REASON_INDEX_FAILED = "index_failed";
    public static final String REASON_NOT_READY = "not_ready";
    public static final String REASON_DISABLED = "disabled";
    public static final String REASON_SEED_FAILED = "seed_failed";
    public static final String REASON_EMBEDDING_UNAVAILABLE = "embedding_unavailable";
    public static final String REASON_ES_UNAVAILABLE = "es_unavailable";
    public static final String REASON_THRESHOLDS_INVALID = "thresholds_invalid";
    public static final String REASON_THRESHOLDS_MISMATCH = "thresholds_mismatch";
    public static final String REASON_INIT_FAILED = "init_failed";

    private static final Logger log = LoggerFactory.getLogger(SemanticRouteClassifier.class);
    private static final int SEED_BATCH = 16;
    private static final String THRESHOLD_BOOTSTRAP = "bootstrap";

    private final SemanticRouteSettings settings;
    private final RouteIntentSeeds.Catalog catalog;
    private final EmbeddingClient embeddings;
    private final RouteIntentIndex index;
    private final EmbeddingCircuitBreaker breaker;
    private final String modelId;
    private final String modelDigest;
    private final String seedFingerprint;
    private final SemanticThresholds thresholds;
    private final String thresholdVersion;
    private final boolean ready;
    private final String unavailableReason;
    private final String unavailableCode;

    private SemanticRouteClassifier(
            SemanticRouteSettings settings,
            RouteIntentSeeds.Catalog catalog,
            EmbeddingClient embeddings,
            RouteIntentIndex index,
            EmbeddingCircuitBreaker breaker,
            String modelDigest,
            String seedFingerprint,
            SemanticThresholds thresholds,
            boolean ready,
            String unavailableReason,
            String unavailableCode) {
        this.settings = settings == null ? SemanticRouteSettings.disabled() : settings;
        this.catalog = catalog;
        this.embeddings = embeddings;
        this.index = index;
        this.breaker = breaker == null ? new EmbeddingCircuitBreaker(3, 60, 30) : breaker;
        this.modelId = this.settings.embeddingModel();
        this.modelDigest = modelDigest == null ? "" : modelDigest;
        this.seedFingerprint = seedFingerprint == null ? "" : seedFingerprint;
        this.thresholds = thresholds;
        this.thresholdVersion =
                thresholds == null ? THRESHOLD_BOOTSTRAP : thresholds.calibrationVersion();
        this.ready = ready;
        this.unavailableReason = unavailableReason == null ? "" : unavailableReason;
        this.unavailableCode = unavailableCode == null ? "" : unavailableCode;
    }

    public static SemanticRouteClassifier disabled(String reason) {
        return disabled(reason, REASON_DISABLED);
    }

    public static SemanticRouteClassifier disabled(String reason, String reasonCode) {
        return new SemanticRouteClassifier(
                SemanticRouteSettings.disabled(),
                null,
                null,
                null,
                null,
                "",
                "",
                null,
                false,
                reason,
                reasonCode);
    }

    public static SemanticRouteClassifier start(SemanticRouteSettings settings) {
        return start(
                settings,
                RouteIntentSeeds.RESOURCE,
                settings == null ? "" : settings.index(),
                RouteIntentSeeds.KB_LABELS);
    }

    /**
     * 通用入口：同一套嵌入/ES 配置可承载多个独立索引（如薪酬语义桶）。
     *
     * @param resource 种子资源路径
     * @param indexOverride 固定索引名覆盖；空串表示按指纹自动生成（仅单实例回滚才应覆盖）
     * @param requiredLabels 种子必须包含的标签，防止误用其它资源的种子文件
     */
    public static SemanticRouteClassifier start(
            SemanticRouteSettings settings,
            String resource,
            String indexOverride,
            List<String> requiredLabels) {
        if (settings == null || !settings.enabled()) {
            log.info("[知识库][语义] 未启用（payroll.router.semantic.enabled=false）");
            return disabled("未启用", REASON_DISABLED);
        }
        RouteIntentSeeds.Catalog catalog;
        try {
            catalog = RouteIntentSeeds.loadClasspath(resource, requiredLabels);
        } catch (RuntimeException e) {
            log.warn("[知识库][语义] 种子加载失败，语义路由关闭：{}", rootMessage(e));
            return disabled("种子加载失败", REASON_SEED_FAILED);
        }
        OllamaEmbeddingClient queries =
                new OllamaEmbeddingClient(
                        settings.embeddingBaseUrl(),
                        settings.embeddingModel(),
                        settings.embeddingDim(),
                        Duration.ofMillis(settings.timeoutMs()));
        if (!queries.available()) {
            log.warn(
                    "[知识库][语义] 嵌入模型 {} 不可用，语义路由关闭；执行 ollama pull {} 后重启 runtime",
                    settings.embeddingModel(),
                    settings.embeddingModel());
            return disabled("嵌入模型不可用", REASON_EMBEDDING_UNAVAILABLE);
        }
        String digest = queries.modelDigest();
        if (digest.isEmpty()) {
            log.warn(
                    "[知识库][语义] 读取模型 {} digest 失败，索引名退化为 unknown；阈值文件将无法通过绑定校验",
                    settings.embeddingModel());
        }
        String fingerprint =
                catalog.fingerprint(settings.embeddingDim(), RouteIntentSeeds.SCORE_VERSION);
        SemanticThresholds thresholds;
        try {
            Optional<SemanticThresholds> loaded = SemanticThresholds.loadClasspath();
            thresholds = loaded.orElse(null);
            if (thresholds != null) {
                thresholds.validate(digest, settings.embeddingDim(), fingerprint);
            }
        } catch (IllegalStateException e) {
            log.error(
                    "[知识库][语义] 阈值文件与当前模型/种子不匹配，拒绝启用：{}；种子指纹={}，digest={}，dim={}",
                    rootMessage(e),
                    fingerprint,
                    digest,
                    settings.embeddingDim());
            return disabled(rootMessage(e), REASON_THRESHOLDS_MISMATCH);
        } catch (RuntimeException e) {
            log.error(
                    "[知识库][语义] 阈值文件不可用，拒绝启用：{}；种子指纹={}，digest={}，dim={}",
                    rootMessage(e),
                    fingerprint,
                    digest,
                    settings.embeddingDim());
            return disabled(rootMessage(e), REASON_THRESHOLDS_INVALID);
        }
        String indexName =
                RouteIntentStore.indexName(
                        settings.embeddingDim(), digest, fingerprint, indexOverride);
        EmbeddingClient seeder =
                new OllamaEmbeddingClient(
                        settings.embeddingBaseUrl(),
                        settings.embeddingModel(),
                        settings.embeddingDim(),
                        Duration.ofSeconds(settings.seedTimeoutSeconds()));
        RouteIntentStore store =
                new RouteIntentStore(
                        settings.esUrl(),
                        settings.esUsername(),
                        settings.esPassword(),
                        indexName,
                        settings.embeddingDim());
        try {
            if (!store.ping()) {
                log.warn("[知识库][语义] Elasticsearch 不可达（{}），语义路由关闭", settings.esUrl());
                store.close();
                return disabled("ES 不可达", REASON_ES_UNAVAILABLE);
            }
            store.ensureIndex();
            bootstrap(store, seeder, catalog, fingerprint, settings.embeddingModel());
            log.info(
                    "[知识库][语义] 已启用：index={}，model={}，digest={}，指纹={}，阈值={}，top-mode={}",
                    indexName,
                    settings.embeddingModel(),
                    digest,
                    fingerprint,
                    thresholds == null ? THRESHOLD_BOOTSTRAP : thresholds.calibrationVersion(),
                    settings.topMode());
            return new SemanticRouteClassifier(
                    settings,
                    catalog,
                    queries,
                    store,
                    new EmbeddingCircuitBreaker(3, 60, 30),
                    digest,
                    fingerprint,
                    thresholds,
                    true,
                    "",
                    "");
        } catch (RuntimeException e) {
            log.warn("[知识库][语义] 初始化失败，语义路由关闭：{}", rootMessage(e));
            store.close();
            return disabled(rootMessage(e), REASON_INIT_FAILED);
        }
    }

    /** 测试工厂：允许注入内存索引、嵌入桩与熔断时钟。 */
    static SemanticRouteClassifier create(
            SemanticRouteSettings settings,
            RouteIntentSeeds.Catalog catalog,
            EmbeddingClient embeddings,
            RouteIntentIndex index,
            EmbeddingCircuitBreaker breaker,
            String modelDigest,
            String seedFingerprint,
            SemanticThresholds thresholds) {
        return new SemanticRouteClassifier(
                settings,
                catalog,
                embeddings,
                index,
                breaker,
                modelDigest,
                seedFingerprint,
                thresholds,
                true,
                "",
                "");
    }

    /** 索引缺失或条数不符时写入一次；同指纹重放不重复写。 */
    static void bootstrap(
            RouteIntentIndex index,
            EmbeddingClient seeder,
            RouteIntentSeeds.Catalog catalog,
            String fingerprint,
            String model) {
        long expected = catalog.samples().size();
        if (index.count(fingerprint, model) == expected) {
            return;
        }
        long startedAt = System.currentTimeMillis();
        seed(index, seeder, catalog, fingerprint, model);
        log.info(
                "[知识库][语义] 已重建意图索引：指纹 {}，模型 {}，样本 {} 条，耗时 {}ms",
                fingerprint,
                model,
                expected,
                System.currentTimeMillis() - startedAt);
    }

    public boolean ready() {
        return ready;
    }

    public String modelDigest() {
        return modelDigest;
    }

    public String seedFingerprint() {
        return seedFingerprint;
    }

    public String thresholdVersion() {
        return thresholdVersion;
    }

    public String unavailableCode() {
        return unavailableCode;
    }

    public SemanticRouteSettings settings() {
        return settings;
    }

    public Decision classify(String question) {
        if (!ready) {
            return Decision.unavailable(unavailableReason, unavailableCode);
        }
        long startedAt = System.currentTimeMillis();
        Decision decision = doClassify(question, startedAt);
        SemanticRouteMetrics.record(decision, decision.elapsedMs());
        return decision;
    }

    private Decision doClassify(String question, long startedAt) {
        if (question == null || question.isBlank()) {
            return unavailable("问题为空", REASON_BLANK, startedAt);
        }
        if (!breaker.allow()) {
            log.debug("[知识库][语义] 嵌入熔断打开，本轮交回 L2");
            return unavailable("嵌入熔断", REASON_BREAKER_OPEN, startedAt);
        }
        float[] vector;
        try {
            vector = embeddings.embed(question.trim());
        } catch (RuntimeException e) {
            breaker.recordFailure();
            log.warn("[知识库][语义] 嵌入失败，回退模型路由：{}", rootMessage(e));
            return unavailable("嵌入失败", REASON_EMBEDDING_FAILED, startedAt);
        }
        breaker.recordSuccess();
        List<Hit> hits;
        try {
            hits =
                    settings.collapse()
                            ? index.topPerLabel(seedFingerprint, modelId, vector, catalog.labels())
                            : index.top(seedFingerprint, modelId, vector, catalog.samples().size());
        } catch (RuntimeException e) {
            log.warn("[知识库][语义] 检索失败，回退模型路由：{}", rootMessage(e));
            return unavailable("检索失败", REASON_INDEX_FAILED, startedAt);
        }
        Decision decision = decideWithThresholds(hits, startedAt);
        log.info(
                "[知识库][语义] label={}，score={}，top2={}，margin={}，confident={}，qlen={}，耗时={}ms",
                decision.label(),
                format(decision.score()),
                decision.top2Label().isEmpty()
                        ? "-"
                        : decision.top2Label() + "@" + format(decision.top2Score()),
                format(decision.margin()),
                decision.confident(),
                question.trim().length(),
                decision.elapsedMs());
        return decision;
    }

    private Decision decideWithThresholds(List<Hit> hits, long startedAt) {
        List<Map.Entry<String, Double>> ranked = rank(hits);
        if (ranked.isEmpty()) {
            return unavailable("无种子命中", REASON_NO_HITS, startedAt);
        }
        String label = ranked.get(0).getKey();
        double top = ranked.get(0).getValue();
        double second = ranked.size() > 1 ? ranked.get(1).getValue() : 0D;
        String secondLabel = ranked.size() > 1 ? ranked.get(1).getKey() : "";
        double margin = top - second;
        double minScore =
                thresholds == null
                        ? settings.minScore()
                        : thresholds.score(label, settings.minScore());
        double minMargin = thresholds == null ? settings.margin() : thresholds.margin();
        boolean confident = top >= minScore && margin >= minMargin;
        String reasonCode = confident ? REASON_OK : REASON_LOW_CONFIDENCE;
        String reason =
                confident
                        ? ""
                        : top < minScore
                                ? "低于标签阈值（" + format(minScore) + "）"
                                : "分差不达标（" + format(minMargin) + "）";
        return new Decision(
                confident,
                label,
                top,
                margin,
                reason,
                reasonCode,
                SOURCE_SEMANTIC,
                secondLabel,
                second,
                modelDigest,
                seedFingerprint,
                thresholdVersion,
                settings.embeddingDim(),
                settings.collapse(),
                Math.max(0L, System.currentTimeMillis() - startedAt),
                "");
    }

    /** 按标签取最高分并排序；collapse 与 full 两种检索都走同一归并，保证对拍一致。 */
    static List<Map.Entry<String, Double>> rank(List<Hit> hits) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        Map<String, Double> best = new HashMap<>();
        for (Hit hit : hits) {
            if (hit == null || hit.label() == null || hit.label().isBlank()) {
                continue;
            }
            best.merge(hit.label(), hit.score(), Math::max);
        }
        List<Map.Entry<String, Double>> ranked = new ArrayList<>(best.entrySet());
        ranked.sort((left, right) -> Double.compare(right.getValue(), left.getValue()));
        return ranked;
    }

    /** 兼容入口：固定阈值判定，供既有测试与外部调用。 */
    public static Decision decide(List<Hit> hits, double minScore, double minMargin) {
        List<Map.Entry<String, Double>> ranked = rank(hits);
        if (ranked.isEmpty()) {
            return Decision.unavailable("无种子命中", REASON_NO_HITS);
        }
        double top = ranked.get(0).getValue();
        double second = ranked.size() > 1 ? ranked.get(1).getValue() : 0D;
        double margin = top - second;
        boolean confident = top >= minScore && margin >= minMargin;
        return new Decision(
                confident,
                ranked.get(0).getKey(),
                top,
                margin,
                confident ? "" : "低置信",
                confident ? REASON_OK : REASON_LOW_CONFIDENCE,
                SOURCE_SEMANTIC,
                ranked.size() > 1 ? ranked.get(1).getKey() : "",
                second,
                "",
                "",
                THRESHOLD_BOOTSTRAP,
                0,
                true,
                0L,
                "");
    }

    private static void seed(
            RouteIntentIndex index,
            EmbeddingClient seeder,
            RouteIntentSeeds.Catalog catalog,
            String fingerprint,
            String model) {
        List<RouteIntentSeeds.Sample> samples = catalog.samples();
        List<float[]> vectors = new ArrayList<>(samples.size());
        for (int i = 0; i < samples.size(); i += SEED_BATCH) {
            int end = Math.min(i + SEED_BATCH, samples.size());
            List<String> texts = new ArrayList<>(end - i);
            for (int j = i; j < end; j++) {
                texts.add(samples.get(j).question());
            }
            vectors.addAll(seeder.embedAll(texts));
        }
        index.replace(fingerprint, model, samples, vectors);
    }

    private static Decision unavailable(String reason, String reasonCode, long startedAt) {
        return new Decision(
                false,
                LABEL_UNAVAILABLE,
                0D,
                0D,
                reason,
                reasonCode,
                SOURCE_SEMANTIC,
                "",
                0D,
                "",
                "",
                "",
                0,
                true,
                Math.max(0L, System.currentTimeMillis() - startedAt),
                reasonCode);
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getMessage() == null
                ? current.getClass().getSimpleName()
                : current.getMessage();
    }

    @Override
    public void close() {
        if (index != null) {
            index.close();
        }
    }

    public record Hit(String label, double score) {
    }

    /**
     * 判定快照：top1/top2、耗时与环境绑定（模型 digest、种子指纹、阈值版本）供影子事件与
     * {@code routing_json} 落库；{@code source} 固定为 semantic，便于与 L0/L2 区分。
     */
    public record Decision(
            boolean confident,
            String label,
            double score,
            double margin,
            String reason,
            String reasonCode,
            String source,
            String top2Label,
            double top2Score,
            String modelDigest,
            String seedFingerprint,
            String thresholdVersion,
            int modelDim,
            boolean collapse,
            long elapsedMs,
            String unavailableCode) {

        public Decision {
            label = label == null || label.isBlank() ? LABEL_UNAVAILABLE : label;
            reason = reason == null ? "" : reason;
            reasonCode = reasonCode == null || reasonCode.isBlank() ? "unknown" : reasonCode;
            source = source == null || source.isBlank() ? SOURCE_SEMANTIC : source;
            top2Label = top2Label == null ? "" : top2Label;
            modelDigest = modelDigest == null ? "" : modelDigest;
            seedFingerprint = seedFingerprint == null ? "" : seedFingerprint;
            thresholdVersion = thresholdVersion == null ? "" : thresholdVersion;
            modelDim = Math.max(0, modelDim);
            elapsedMs = Math.max(0L, elapsedMs);
            unavailableCode = unavailableCode == null ? "" : unavailableCode;
        }

        /** 旧快照/外部构造兼容：环境字段留空，由调用方决定是否补齐。 */
        public Decision(
                boolean confident, String label, double score, double margin, String reason) {
            this(
                    confident,
                    label,
                    score,
                    margin,
                    reason,
                    confident ? REASON_OK : REASON_LOW_CONFIDENCE,
                    SOURCE_SEMANTIC,
                    "",
                    0D,
                    "",
                    "",
                    "",
                    0,
                    true,
                    0L,
                    confident ? "" : REASON_LOW_CONFIDENCE);
        }

        public static Decision unavailable(String reason) {
            return unavailable(reason, REASON_NOT_READY);
        }

        public static Decision unavailable(String reason, String reasonCode) {
            return new Decision(
                    false,
                    LABEL_UNAVAILABLE,
                    0D,
                    0D,
                    reason,
                    reasonCode,
                    SOURCE_SEMANTIC,
                    "",
                    0D,
                    "",
                    "",
                    "",
                    0,
                    true,
                    0L,
                    reasonCode);
        }
    }
}
