package io.agentscope.examples.payroll.kb;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 重排服务级配置：模型与地址是部署属性，不随知识库配置版本变化。 */
@Component
public class KbRerankSettings {

    public enum Provider {
        HEURISTIC,
        TEI
    }

    private static final int MIN_TIMEOUT_MS = 100;
    private static final int MAX_TIMEOUT_MS = 5000;
    private static final int MIN_CONNECT_TIMEOUT_MS = 50;
    private static final int MAX_CONNECT_TIMEOUT_MS = 2000;
    private static final int MIN_MAX_CHARS = 200;
    private static final int MAX_MAX_CHARS = 8000;
    private static final int MIN_MAX_CANDIDATES = 1;
    private static final int MAX_MAX_CANDIDATES = 100;

    private final Provider provider;
    private final String baseUrl;
    private final String modelId;
    private final int timeoutMs;
    private final int connectTimeoutMs;
    private final int maxChars;
    private final int maxCandidates;
    private final int breakerFailures;
    private final int breakerCooldownSeconds;

    public KbRerankSettings(
            @Value("${payroll.kb.retrieval.rerank.provider:heuristic}") String provider,
            @Value("${payroll.kb.retrieval.rerank.base-url:http://127.0.0.1:8081}") String baseUrl,
            @Value("${payroll.kb.retrieval.rerank.model-id:BAAI/bge-reranker-v2-m3}")
                    String modelId,
            @Value("${payroll.kb.retrieval.rerank.timeout-ms:500}") int timeoutMs,
            @Value("${payroll.kb.retrieval.rerank.connect-timeout-ms:200}") int connectTimeoutMs,
            @Value("${payroll.kb.retrieval.rerank.max-chars:1200}") int maxChars,
            @Value("${payroll.kb.retrieval.rerank.max-candidates:20}") int maxCandidates,
            @Value("${payroll.kb.retrieval.rerank.breaker-failures:3}") int breakerFailures,
            @Value("${payroll.kb.retrieval.rerank.breaker-cooldown-seconds:30}")
                    int breakerCooldownSeconds) {
        this.provider = parseProvider(provider);
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.modelId =
                modelId == null || modelId.isBlank() ? "BAAI/bge-reranker-v2-m3" : modelId.trim();
        this.timeoutMs = requireRange("timeout-ms", timeoutMs, MIN_TIMEOUT_MS, MAX_TIMEOUT_MS);
        this.connectTimeoutMs =
                requireRange(
                        "connect-timeout-ms",
                        connectTimeoutMs,
                        MIN_CONNECT_TIMEOUT_MS,
                        MAX_CONNECT_TIMEOUT_MS);
        if (this.connectTimeoutMs > this.timeoutMs) {
            throw new IllegalStateException(
                    "payroll.kb.retrieval.rerank.connect-timeout-ms 不能大于 timeout-ms");
        }
        this.maxChars = requireRange("max-chars", maxChars, MIN_MAX_CHARS, MAX_MAX_CHARS);
        this.maxCandidates =
                requireRange(
                        "max-candidates", maxCandidates, MIN_MAX_CANDIDATES, MAX_MAX_CANDIDATES);
        this.breakerFailures = requireRange("breaker-failures", breakerFailures, 1, 100);
        this.breakerCooldownSeconds =
                requireRange("breaker-cooldown-seconds", breakerCooldownSeconds, 1, 3600);
        if (this.provider == Provider.TEI && this.baseUrl.isBlank()) {
            throw new IllegalStateException(
                    "payroll.kb.retrieval.rerank.base-url 在 provider=tei 时不能为空");
        }
    }

    private static Provider parseProvider(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (value.isEmpty() || "HEURISTIC".equals(value)) {
            return Provider.HEURISTIC;
        }
        if ("TEI".equals(value)) {
            return Provider.TEI;
        }
        throw new IllegalStateException(
                "payroll.kb.retrieval.rerank.provider 仅支持 heuristic/tei，实际：" + raw);
    }

    private static int requireRange(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalStateException(
                    "payroll.kb.retrieval.rerank." + name + " 必须在 " + min + " 到 " + max + " 之间");
        }
        return value;
    }

    public Provider provider() {
        return provider;
    }

    public boolean tei() {
        return provider == Provider.TEI;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String modelId() {
        return modelId;
    }

    public int timeoutMs() {
        return timeoutMs;
    }

    public int connectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int maxChars() {
        return maxChars;
    }

    public int maxCandidates() {
        return maxCandidates;
    }

    public int breakerFailures() {
        return breakerFailures;
    }

    public int breakerCooldownSeconds() {
        return breakerCooldownSeconds;
    }
}