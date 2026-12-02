package io.agentscope.examples.payroll.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 语义路由种子：类路径上的 3×30 条标注问句，随应用打包，运行期按内容指纹自举索引。
 *
 * <p>{@code version} 只作人可读日志；是否重建由 {@link Catalog#fingerprint(int, String)}
 * 决定——种子内容、标签集合、维度与打分脚本任一变化都会换指纹。
 */
public final class RouteIntentSeeds {

    public static final String RESOURCE = "/routing/route-intents.json";

    /** 打分脚本版本：cosineSimilarity + 1.0；脚本语义变化必须改这里以触发重建。 */
    public static final String SCORE_VERSION = "cosine+1.0/v1";

    /** 非薪酬语义层固定要求的三个标签；薪酬桶使用独立资源与标签集。 */
    public static final List<String> KB_LABELS =
            List.of(
                    SemanticRouteClassifier.LABEL_KB_READ,
                    SemanticRouteClassifier.LABEL_KB_ADMIN,
                    SemanticRouteClassifier.LABEL_OTHER);

    private static final ObjectMapper JSON = new ObjectMapper();

    private RouteIntentSeeds() {
    }

    public record Sample(String label, String question) {
    }

    public record Catalog(String version, List<String> labels, List<Sample> samples) {

        public Catalog {
            labels = List.copyOf(labels);
            samples = List.copyOf(samples);
        }

        public long count(String label) {
            return samples.stream().filter(sample -> sample.label().equals(label)).count();
        }

        /**
         * 内容指纹：种子（标签+问句，排序后）、标签集合、维度与打分脚本的 SHA-256 前 16 位。
         *
         * <p>与 {@code version} 无关，避免人工版本号漂移；排序保证种子文件重排不触发重建。
         */
        public String fingerprint(int dim, String scoreVersion) {
            StringBuilder canonical = new StringBuilder();
            canonical.append("dim=").append(dim).append('\n');
            canonical.append("score=").append(scoreVersion == null ? "" : scoreVersion).append('\n');
            List<String> sortedLabels = new ArrayList<>(labels);
            sortedLabels.sort(Comparator.naturalOrder());
            canonical.append("labels=").append(String.join(",", sortedLabels)).append('\n');
            samples.stream()
                    .sorted(
                            Comparator.comparing(Sample::label)
                                    .thenComparing(Sample::question))
                    .forEach(
                            sample ->
                                    canonical
                                            .append(sample.label())
                                            .append('\t')
                                            .append(sample.question())
                                            .append('\n'));
            return sha256Hex(canonical.toString()).substring(0, 16);
        }
    }

    public static Catalog loadClasspath() {
        return loadClasspath(RESOURCE, KB_LABELS);
    }

    public static Catalog loadClasspath(String resource, List<String> requiredLabels) {
        try (InputStream in = RouteIntentSeeds.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("缺少语义路由种子文件 " + resource);
            }
            return parse(in, requiredLabels);
        } catch (IOException e) {
            throw new IllegalStateException("读取语义路由种子失败：" + e.getMessage(), e);
        }
    }

    static Catalog parse(InputStream in) throws IOException {
        return parse(in, KB_LABELS);
    }

    static Catalog parse(InputStream in, List<String> requiredLabels) throws IOException {
        JsonNode root = JSON.readTree(in);
        String version = root.path("version").asText("").trim();
        if (version.isEmpty()) {
            throw new IllegalStateException("语义路由种子缺少 version");
        }
        List<String> labels = new ArrayList<>();
        for (JsonNode label : root.path("labels")) {
            String value = label.asText("").trim();
            if (!value.isEmpty()) {
                labels.add(value);
            }
        }
        Set<String> known = new LinkedHashSet<>(labels);
        for (String required : requiredLabels) {
            if (!known.contains(required)) {
                throw new IllegalStateException("语义路由种子缺少标签 " + required);
            }
        }
        List<Sample> samples = new ArrayList<>();
        for (JsonNode node : root.path("samples")) {
            String label = node.path("label").asText("").trim();
            String question = node.path("question").asText("").trim();
            if (!known.contains(label)) {
                throw new IllegalStateException("语义路由种子含未知标签：" + label);
            }
            if (question.isEmpty()) {
                throw new IllegalStateException("语义路由种子含空问句（" + label + "）");
            }
            samples.add(new Sample(label, question));
        }
        for (String label : labels) {
            long count = samples.stream().filter(sample -> sample.label().equals(label)).count();
            if (count == 0) {
                throw new IllegalStateException("语义路由种子标签无样本：" + label);
            }
        }
        return new Catalog(version, labels, samples);
    }

    static String sha256Hex(String value) {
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
}
