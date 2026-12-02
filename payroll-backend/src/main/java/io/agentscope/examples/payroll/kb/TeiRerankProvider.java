package io.agentscope.examples.payroll.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TEI（text-embeddings-inference）重排客户端：一次批量请求 /rerank。
 *
 * <p>请求 raw_scores=true 取 logit，客户端 sigmoid 映射到 (0,1)；分数只用于排序，
 * 不是校准概率。响应缺失、重复或非有限分数一律按降级处理，不猜测。
 */
final class TeiRerankProvider implements RerankProvider {

    static final String NAME = "tei";

    private final ObjectMapper mapper;
    private final HttpClient http;
    private final String baseUrl;
    private final int timeoutMs;
    private final int maxChars;

    TeiRerankProvider(
            ObjectMapper mapper,
            String baseUrl,
            int timeoutMs,
            int connectTimeoutMs,
            int maxChars) {
        this.mapper = mapper;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.timeoutMs = timeoutMs;
        this.maxChars = maxChars;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Result rerank(String query, List<Candidate> candidates) {
        long started = System.currentTimeMillis();
        List<String> texts = new ArrayList<>(candidates.size());
        int truncated = 0;
        for (Candidate candidate : candidates) {
            String text =
                    candidate.titlePath().isBlank()
                            ? candidate.content()
                            : candidate.titlePath() + "\n" + candidate.content();
            if (text.length() > maxChars) {
                text = text.substring(0, maxChars);
                truncated++;
            }
            texts.add(text);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query == null ? "" : query);
        body.put("texts", texts);
        body.put("truncate", true);
        body.put("raw_scores", true);
        try {
            HttpRequest request =
                    HttpRequest.newBuilder(URI.create(baseUrl + "/rerank"))
                            .timeout(Duration.ofMillis(timeoutMs))
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            mapper.writeValueAsString(body),
                                            StandardCharsets.UTF_8))
                            .build();
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long took = System.currentTimeMillis() - started;
            if (response.statusCode() / 100 != 2) {
                return Result.degraded("HTTP " + response.statusCode(), took, truncated);
            }
            double[] scores = parse(response.body(), candidates.size());
            if (scores == null) {
                return Result.degraded("响应格式不符合预期", took, truncated);
            }
            for (int i = 0; i < scores.length; i++) {
                scores[i] = sigmoid(scores[i]);
            }
            return Result.ok(scores, took, truncated);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.degraded(
                    "请求被中断", System.currentTimeMillis() - started, truncated);
        } catch (IOException | RuntimeException e) {
            return Result.degraded(
                    rootMessage(e), System.currentTimeMillis() - started, truncated);
        }
    }

    /** 响应必须恰好覆盖每个候选一次；否则返回 null 交给上层降级。 */
    private double[] parse(String body, int size) {
        try {
            JsonNode root = mapper.readTree(body);
            if (root == null || !root.isArray() || root.size() != size) {
                return null;
            }
            double[] scores = new double[size];
            boolean[] seen = new boolean[size];
            for (JsonNode node : root) {
                int index = node.path("index").asInt(-1);
                double score = node.path("score").asDouble(Double.NaN);
                if (index < 0 || index >= size || seen[index] || !Double.isFinite(score)) {
                    return null;
                }
                seen[index] = true;
                scores[index] = score;
            }
            return scores;
        } catch (IOException e) {
            return null;
        }
    }

    private static double sigmoid(double logit) {
        return 1.0 / (1.0 + Math.exp(-logit));
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}