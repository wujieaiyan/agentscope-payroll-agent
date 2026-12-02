package io.agentscope.examples.payroll.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 校准阈值文件：按 label 的原始 cosine 阈值 + 统一 margin，绑定模型 digest、维度与种子指纹。
 *
 * <p>文件存在但绑定信息不匹配时拒绝启用（不得静默套用旧阈值）；文件缺失表示尚未校准，
 * 由调用方回退到配置里的 bootstrap 阈值并显式告警。
 */
public record SemanticThresholds(
        String modelDigest,
        int dim,
        String seedFingerprint,
        String calibrationVersion,
        String coordinateSpace,
        Map<String, Double> thresholds,
        double margin) {

    public static final String RESOURCE = "/routing/semantic-thresholds.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    public SemanticThresholds {
        modelDigest = modelDigest == null ? "" : modelDigest.trim();
        seedFingerprint = seedFingerprint == null ? "" : seedFingerprint.trim();
        calibrationVersion =
                calibrationVersion == null || calibrationVersion.isBlank()
                        ? "uncalibrated"
                        : calibrationVersion.trim();
        coordinateSpace =
                coordinateSpace == null || coordinateSpace.isBlank()
                        ? "cosine"
                        : coordinateSpace.trim();
        thresholds = thresholds == null ? Map.of() : Map.copyOf(thresholds);
        thresholds.forEach(
                (label, value) -> {
                    if (value == null || value < 0 || value > 1) {
                        throw new IllegalArgumentException(
                                "阈值文件 label=" + label + " 的阈值必须位于 [0,1]，实际 " + value);
                    }
                });
        if (margin < 0 || margin >= 1) {
            throw new IllegalArgumentException("阈值文件 margin 必须位于 [0,1)，实际 " + margin);
        }
    }

    /** 类路径存在则加载；不存在返回 empty，由调用方决定回退策略。 */
    public static Optional<SemanticThresholds> loadClasspath() {
        try (InputStream in = SemanticThresholds.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                return Optional.empty();
            }
            return Optional.of(parse(in));
        } catch (IOException e) {
            throw new IllegalStateException("读取语义阈值文件失败：" + e.getMessage(), e);
        }
    }

    static SemanticThresholds parse(InputStream in) throws IOException {
        JsonNode root = JSON.readTree(in);
        Map<String, Double> thresholds = new LinkedHashMap<>();
        JsonNode node = root.path("thresholds");
        node.fieldNames()
                .forEachRemaining(
                        label -> {
                            double value = node.path(label).asDouble(Double.NaN);
                            if (Double.isNaN(value) || value < 0 || value > 1) {
                                throw new IllegalArgumentException(
                                        "阈值文件 label=" + label + " 的阈值非法：" + node.path(label));
                            }
                            thresholds.put(label, value);
                        });
        double margin = root.path("margin").asDouble(Double.NaN);
        if (Double.isNaN(margin)) {
            throw new IllegalArgumentException("阈值文件缺少 margin");
        }
        return new SemanticThresholds(
                root.path("model_digest").asText(""),
                root.path("dim").asInt(0),
                root.path("seed_fingerprint").asText(""),
                root.path("calibration_version").asText(""),
                root.path("coordinate_space").asText(""),
                thresholds,
                margin);
    }

    /** 启动绑定校验：任一不匹配即拒绝启用并给出期望/实际值。 */
    public void validate(String digest, int expectedDim, String fingerprint) {
        if (!modelDigest.equals(digest == null ? "" : digest)) {
            throw new IllegalStateException(
                    "阈值文件模型 digest 不匹配：期望 " + modelDigest + "，实际 " + digest);
        }
        if (dim != expectedDim) {
            throw new IllegalStateException(
                    "阈值文件维度不匹配：期望 " + dim + "，实际 " + expectedDim);
        }
        if (!seedFingerprint.equals(fingerprint == null ? "" : fingerprint)) {
            throw new IllegalStateException(
                    "阈值文件种子指纹不匹配：期望 " + seedFingerprint + "，实际 " + fingerprint);
        }
    }

    public double score(String label, double fallback) {
        Double value = thresholds.get(label);
        return value == null ? fallback : value;
    }
}
