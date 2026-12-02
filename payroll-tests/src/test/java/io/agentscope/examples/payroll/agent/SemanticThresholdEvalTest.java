package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.support.JsonSupport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 校准集闸门（eval，默认不跑）：需要真实校准集、阈值文件与可用的 Ollama/ES。
 *
 * <p>校准集未达到 §8.2 的规模与真实样本占比时直接跳过，绝不把种子自测当校准结论。
 */
@Tag("eval")
class SemanticThresholdEvalTest {

    private static final Path DATASET =
            Path.of("src/test/resources/routing/semantic-calibration.jsonl");

    @Test
    @DisplayName("holdout precision ≥ 0.95、kb_admin recall ≥ 0.9、other 误判 ≤ 2%")
    void holdoutMeetsQualityGate() throws IOException {
        Assumptions.assumeTrue(
                Boolean.getBoolean("payroll.eval.semantic"),
                "默认跳过：设置 -Dpayroll.eval.semantic=true 并准备真实校准集后运行");
        List<CalibrationSample> samples = load();
        long real = samples.stream().filter(sample -> "real".equals(sample.source())).count();
        Assumptions.assumeTrue(
                samples.size() >= 200,
                "校准集规模不足（当前 " + samples.size() + "，要求 ≥200），见规格 §8.2");
        Assumptions.assumeTrue(
                real * 1.0 / samples.size() >= 0.3,
                "真实样本占比不足（" + real + "/" + samples.size() + "），不得据此开量");
        Assumptions.assumeTrue(
                SemanticThresholds.loadClasspath().isPresent(),
                "缺少 semantic-thresholds.json，先完成 §8.4 校准");

        SemanticRouteClassifier classifier = SemanticRouteClassifier.start(settings());
        try {
            Assumptions.assumeTrue(
                    classifier.ready(), "语义路由未就绪：" + classifier.unavailableCode());
            Map<String, int[]> matrix = new LinkedHashMap<>();
            int confident = 0;
            int correct = 0;
            int otherFalsePositive = 0;
            int otherGold = 0;
            for (CalibrationSample sample : samples) {
                if (!"holdout".equals(sample.split())) {
                    continue;
                }
                SemanticRouteClassifier.Decision decision = classifier.classify(sample.question());
                if (SemanticRouteClassifier.LABEL_OTHER.equals(sample.label())) {
                    otherGold++;
                }
                if (!decision.confident()) {
                    continue;
                }
                confident++;
                matrix.computeIfAbsent(sample.label(), key -> new int[3])[0]++;
                if (sample.label().equals(decision.label())) {
                    correct++;
                    matrix.get(sample.label())[1]++;
                } else {
                    matrix.get(sample.label())[2]++;
                    if (SemanticRouteClassifier.LABEL_OTHER.equals(decision.label())) {
                        otherFalsePositive++;
                    }
                }
            }
            print(matrix, confident, correct, otherFalsePositive, otherGold);
            Assumptions.assumeTrue(confident >= 30, "holdout 高置信样本不足，CI 过宽");
            double precision = correct * 1.0 / confident;
            assertTrue(precision >= 0.95, "整体 precision 未达标：" + precision);
            int[] admin = matrix.getOrDefault(SemanticRouteClassifier.LABEL_KB_ADMIN, new int[3]);
            long adminGold =
                    samples.stream()
                            .filter(
                                    sample ->
                                            "holdout".equals(sample.split())
                                                    && SemanticRouteClassifier.LABEL_KB_ADMIN
                                                            .equals(sample.label()))
                            .count();
            double recall = adminGold == 0 ? 1D : admin[1] * 1.0 / adminGold;
            assertTrue(recall >= 0.90, "kb_admin recall 未达标：" + recall);
            if (otherGold > 0) {
                double veto = otherFalsePositive * 1.0 / otherGold;
                assertTrue(veto <= 0.02, "other 误判率过高：" + veto);
            }
        } finally {
            classifier.close();
        }
    }

    private static void print(
            Map<String, int[]> matrix, int confident, int correct, int otherFp, int otherGold) {
        System.out.printf(
                "[语义校准] 高置信=%d，正确=%d，precision=%.3f，other误判=%d/%d%n",
                confident, correct, correct * 1.0 / Math.max(1, confident), otherFp, otherGold);
        matrix.forEach(
                (label, row) ->
                        System.out.printf(
                                "[语义校准] %s：预测=%d，正确=%d，错判=%d%n",
                                label, row[0], row[1], row[2]));
    }

    private static List<CalibrationSample> load() throws IOException {
        List<CalibrationSample> samples = new ArrayList<>();
        for (String line : Files.readAllLines(DATASET, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) {
                samples.add(JsonSupport.fromJson(line, CalibrationSample.class));
            }
        }
        return samples;
    }

    private static SemanticRouteSettings settings() {
        return new SemanticRouteSettings(
                true,
                0.50,
                0.05,
                "",
                300,
                120,
                System.getProperty("payroll.eval.es-url", "http://localhost:9200"),
                System.getProperty("payroll.eval.es-username", ""),
                System.getProperty("payroll.eval.es-password", ""),
                System.getProperty("payroll.eval.ollama-url", "http://localhost:11434"),
                System.getProperty("payroll.eval.embedding-model", "qwen3-embedding:0.6b"),
                Integer.getInteger("payroll.eval.embedding-dim", 1024),
                SemanticRouteSettings.TOP_MODE_COLLAPSE,
                false,
                0.1,
                "",
                "",
                30,
                false,
                30_000);
    }

    private record CalibrationSample(
            String question, String label, String l0Decision, String split, String source) {
    }
}
