package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.examples.payroll.memory.OllamaEmbeddingClient;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 语义阈值校准工具（eval，默认不跑）：留一法扫描 min-score/margin，产出候选阈值文件。
 *
 * <p>只用于生成候选；是否落库仍由 D3（真实数据 + 双人 κ + staging 影子）决定。
 * 种子 90 条可单独跑通流程，但不得用种子自评结论直接开启语义层。
 */
@Tag("eval")
class SemanticThresholdCalibrationTest {

    private static final String EXTRA =
            "src/test/resources/routing/semantic-calibration-extra.jsonl";
    private static final Path CANDIDATE = Path.of("target/semantic-thresholds.candidate.json");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double MIN_PRECISION = 0.98D;
    private static final double MAX_CROSS = 0.05D;
    private static final double MIN_COVERAGE = 0.40D;

    @Test
    @DisplayName("留一法扫描产出与 SemanticThresholds 对齐的候选文件")
    void calibrate() throws IOException {
        Assumptions.assumeTrue(
                Boolean.getBoolean("payroll.eval.calibrate"),
                "默认跳过：设置 -Dpayroll.eval.calibrate=true 并确保 Ollama 可用");
        Files.deleteIfExists(CANDIDATE);

        RouteIntentSeeds.Catalog catalog = RouteIntentSeeds.loadClasspath();
        assertEquals(90, catalog.samples().size(), "种子应为 3×30");
        int dim = Integer.getInteger("payroll.eval.embedding-dim", 1024);
        OllamaEmbeddingClient embeddings =
                new OllamaEmbeddingClient(
                        System.getProperty("payroll.eval.ollama-url", "http://localhost:11434"),
                        System.getProperty("payroll.eval.embedding-model", "qwen3-embedding:0.6b"),
                        dim,
                        Duration.ofSeconds(30));
        Assumptions.assumeTrue(embeddings.available(), "Ollama 或嵌入模型不可用");

        List<Labeled> seeds = new ArrayList<>();
        List<float[]> seedVectors = embedAll(embeddings, questions(catalog.samples()));
        for (int i = 0; i < catalog.samples().size(); i++) {
            RouteIntentSeeds.Sample sample = catalog.samples().get(i);
            seeds.add(new Labeled(sample.question(), sample.label(), seedVectors.get(i), i));
        }
        List<Labeled> extras = loadExtras(catalog, embeddings);

        List<Evaluated> evaluated = new ArrayList<>();
        for (Labeled seed : seeds) {
            evaluated.add(evaluate(seed, seeds, true));
        }
        for (Labeled extra : extras) {
            evaluated.add(evaluate(extra, seeds, false));
        }

        Outcome outcome = sweep(catalog.labels(), evaluated);
        String fingerprint =
                catalog.fingerprint(dim, RouteIntentSeeds.SCORE_VERSION);
        System.out.printf(
                "[阈值校准] 样本=%d（种子=%d，额外=%d），可行=%s，margin=%.2f，阈值=%s，"
                        + "采纳=%d，precision=%.3f，coverage=%.3f%n",
                evaluated.size(),
                seeds.size(),
                extras.size(),
                outcome.feasible(),
                outcome.margin(),
                outcome.thresholds(),
                outcome.accepted(),
                outcome.precision(),
                outcome.coverage());

        if (!outcome.feasible()) {
            assertFalse(Files.exists(CANDIDATE), "无可行解时不得产出候选文件");
            return;
        }
        write(outcome, embeddings.modelDigest(), dim, fingerprint);
        SemanticThresholds candidate;
        try (InputStream in = Files.newInputStream(CANDIDATE)) {
            candidate = SemanticThresholds.parse(in);
        }
        candidate.validate(embeddings.modelDigest(), dim, fingerprint);
        assertEquals(dim, candidate.dim());
        assertTrue(candidate.margin() >= 0D && candidate.margin() < 1D);
        assertTrue(candidate.thresholds().keySet().containsAll(catalog.labels()));
    }

    private static Outcome sweep(List<String> labels, List<Evaluated> samples) {
        Outcome best = Outcome.infeasible();
        for (int mi = 0; mi <= 20; mi++) {
            double margin = mi / 100.0D;
            Map<String, Double> thresholds = new LinkedHashMap<>();
            boolean feasible = true;
            for (String label : labels) {
                Double chosen = null;
                for (int ti = 40; ti <= 95; ti++) {
                    double threshold = ti / 100.0D;
                    int accepted = 0;
                    int correct = 0;
                    for (Evaluated sample : samples) {
                        if (sample.label().equals(label)
                                && sample.margin() >= margin
                                && sample.score() >= threshold) {
                            accepted++;
                            if (sample.label().equals(sample.predicted())) {
                                correct++;
                            }
                        }
                    }
                    if (accepted > 0 && correct * 1.0D / accepted >= MIN_PRECISION) {
                        chosen = threshold;
                        break;
                    }
                }
                if (chosen == null) {
                    feasible = false;
                    break;
                }
                thresholds.put(label, chosen);
            }
            if (!feasible) {
                continue;
            }
            Outcome candidate = aggregate(thresholds, margin, samples);
            if (candidate.feasible()
                    && (candidate.coverage() > best.coverage()
                            || (candidate.coverage() == best.coverage()
                                    && candidate.margin() > best.margin()))) {
                best = candidate;
            }
        }
        return best;
    }

    private static Outcome aggregate(
            Map<String, Double> thresholds, double margin, List<Evaluated> samples) {
        int accepted = 0;
        int correct = 0;
        int cross = 0;
        for (Evaluated sample : samples) {
            double threshold = thresholds.get(sample.predicted());
            if (sample.margin() < margin || sample.score() < threshold) {
                continue;
            }
            accepted++;
            if (sample.label().equals(sample.predicted())) {
                correct++;
            } else if (crossConfusion(sample.label(), sample.predicted())) {
                cross++;
            }
        }
        double precision = accepted == 0 ? 0D : correct * 1.0D / accepted;
        double coverage = accepted * 1.0D / Math.max(1, samples.size());
        double crossRate = cross * 1.0D / Math.max(1, samples.size());
        boolean feasible =
                accepted > 0
                        && precision >= MIN_PRECISION
                        && crossRate <= MAX_CROSS
                        && coverage >= MIN_COVERAGE;
        return new Outcome(
                feasible,
                margin,
                Map.copyOf(thresholds),
                accepted,
                precision,
                coverage);
    }

    private static boolean crossConfusion(String gold, String predicted) {
        return (SemanticRouteClassifier.LABEL_KB_READ.equals(gold)
                        && SemanticRouteClassifier.LABEL_OTHER.equals(predicted))
                || (SemanticRouteClassifier.LABEL_OTHER.equals(gold)
                        && SemanticRouteClassifier.LABEL_KB_READ.equals(predicted));
    }

    private static Evaluated evaluate(
            Labeled sample, List<Labeled> seeds, boolean excludeSelf) {
        Map<String, Double> best = new LinkedHashMap<>();
        for (Labeled seed : seeds) {
            if (excludeSelf && seed.index() == sample.index()) {
                continue;
            }
            best.merge(seed.label(), cosine(sample.vector(), seed.vector()), Math::max);
        }
        String topLabel = "";
        double top = -1D;
        double second = 0D;
        for (Map.Entry<String, Double> entry : best.entrySet()) {
            if (entry.getValue() > top) {
                second = top;
                top = entry.getValue();
                topLabel = entry.getKey();
            } else if (entry.getValue() > second) {
                second = entry.getValue();
            }
        }
        return new Evaluated(
                sample.label(), topLabel, top, Math.max(0D, top - Math.max(0D, second)));
    }

    private static List<Labeled> loadExtras(
            RouteIntentSeeds.Catalog catalog, OllamaEmbeddingClient embeddings)
            throws IOException {
        Path path = Path.of(EXTRA);
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        List<ExtraSample> extras = new ArrayList<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) {
                extras.add(JsonSupport.fromJson(line, ExtraSample.class));
            }
        }
        List<float[]> vectors = embedAll(embeddings, extras.stream().map(ExtraSample::question).toList());
        List<Labeled> labeled = new ArrayList<>();
        for (int i = 0; i < extras.size(); i++) {
            String label = extras.get(i).label();
            if (!catalog.labels().contains(label)) {
                throw new IllegalArgumentException("校准集含未知标签：" + label);
            }
            labeled.add(new Labeled(extras.get(i).question(), label, vectors.get(i), -1 - i));
        }
        return labeled;
    }

    private static List<float[]> embedAll(OllamaEmbeddingClient client, List<String> texts) {
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i += 16) {
            vectors.addAll(client.embedAll(texts.subList(i, Math.min(i + 16, texts.size()))));
        }
        return vectors;
    }

    private static List<String> questions(List<RouteIntentSeeds.Sample> samples) {
        return samples.stream().map(RouteIntentSeeds.Sample::question).toList();
    }

    private static double cosine(float[] left, float[] right) {
        double dot = 0D;
        double leftNorm = 0D;
        double rightNorm = 0D;
        int length = Math.min(left.length, right.length);
        for (int i = 0; i < length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        if (leftNorm == 0D || rightNorm == 0D) {
            return 0D;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }

    private static void write(
            Outcome outcome, String digest, int dim, String fingerprint) throws IOException {
        ObjectNode root = JSON.createObjectNode();
        root.put("model_digest", digest);
        root.put("dim", dim);
        root.put("seed_fingerprint", fingerprint);
        root.put("calibration_version", "calibration-2026-12-03");
        root.put("coordinate_space", "cosine");
        ObjectNode thresholds = root.putObject("thresholds");
        outcome.thresholds().forEach(thresholds::put);
        root.put("margin", outcome.margin());
        ObjectNode metrics = root.putObject("metrics");
        metrics.put("accepted", outcome.accepted());
        metrics.put("accuracy", outcome.precision());
        metrics.put("coverage", outcome.coverage());
        Files.createDirectories(CANDIDATE.getParent());
        Files.writeString(
                CANDIDATE, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                StandardCharsets.UTF_8);
    }

    private record Labeled(String question, String label, float[] vector, int index) {
    }

    private record Evaluated(String label, String predicted, double score, double margin) {
    }

    private record ExtraSample(String question, String label) {
    }

    private record Outcome(
            boolean feasible,
            double margin,
            Map<String, Double> thresholds,
            int accepted,
            double precision,
            double coverage) {

        static Outcome infeasible() {
            return new Outcome(false, 0D, Map.of(), 0, 0D, 0D);
        }
    }
}
