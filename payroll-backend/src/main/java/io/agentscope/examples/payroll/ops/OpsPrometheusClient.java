package io.agentscope.examples.payroll.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.domain.OpsMetricsMalformedException;
import io.agentscope.examples.payroll.domain.OpsMetricsUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Prometheus HTTP API 最小客户端：只暴露 query / query_range / label values。
 *
 * <p>地址与查询串全部来自服务端白名单；响应体超过 1 MiB 直接视为坏响应，避免把外部大对象读进内存。
 */
@Component
public class OpsPrometheusClient {

    private static final Logger log = LoggerFactory.getLogger(OpsPrometheusClient.class);
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    private final OpsMetricsProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient http;

    public OpsPrometheusClient(OpsMetricsProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(properties.connectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    public JsonNode query(String promql) {
        return execute("/api/v1/query", Map.of("query", promql));
    }

    public JsonNode queryRange(String promql, Instant start, Instant end, int stepSeconds) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", promql);
        params.put("start", String.valueOf(start.getEpochSecond()));
        params.put("end", String.valueOf(end.getEpochSecond()));
        params.put("step", String.valueOf(stepSeconds));
        return execute("/api/v1/query_range", params);
    }

    public JsonNode labelValues(String labelName) {
        return execute("/api/v1/label/" + encodePath(labelName) + "/values", Map.of());
    }

    private JsonNode execute(String path, Map<String, String> params) {
        URI uri = URI.create(properties.prometheusUrl() + path + queryString(params));
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(uri)
                        .timeout(properties.requestTimeout())
                        .header("Accept", "application/json")
                        .GET();
        String token = properties.bearerToken();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        long started = System.nanoTime();
        try {
            HttpResponse<InputStream> response =
                    http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            String body;
            try (InputStream stream = response.body()) {
                byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES) {
                    throw new OpsMetricsMalformedException("Prometheus 响应体超过 1 MiB");
                }
                body = new String(bytes, StandardCharsets.UTF_8);
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            int status = response.statusCode();
            if (status / 100 != 2) {
                log.warn("[运行监控] Prometheus 返回非 2xx：path={} status={} 耗时={}ms", path, status, elapsedMs);
                throw new OpsMetricsMalformedException("Prometheus HTTP " + status);
            }
            JsonNode root;
            try {
                root = objectMapper.readTree(body);
            } catch (IOException e) {
                log.warn("[运行监控] Prometheus 响应不是合法 JSON：path={} 耗时={}ms", path, elapsedMs);
                throw new OpsMetricsMalformedException("Prometheus 响应不是合法 JSON", e);
            }
            JsonNode apiStatus = root == null ? null : root.get("status");
            if (apiStatus == null || !"success".equals(apiStatus.asText())) {
                String errorType = root == null ? "unknown" : root.path("errorType").asText("unknown");
                log.warn(
                        "[运行监控] Prometheus 查询失败：path={} status={} errorType={} 耗时={}ms",
                        path,
                        status,
                        errorType,
                        elapsedMs);
                throw new OpsMetricsMalformedException("Prometheus 查询未成功：" + errorType);
            }
            JsonNode data = root.get("data");
            if (data == null || data.isNull()) {
                throw new OpsMetricsMalformedException("Prometheus 响应缺少 data");
            }
            return data;
        } catch (HttpTimeoutException e) {
            log.warn(
                    "[运行监控] Prometheus 请求超时：path={} 耗时={}ms",
                    path,
                    (System.nanoTime() - started) / 1_000_000L);
            throw new OpsMetricsUnavailableException("Prometheus 请求超时", e);
        } catch (IOException e) {
            log.warn(
                    "[运行监控] Prometheus 连接失败：path={} 耗时={}ms 原因={}",
                    path,
                    (System.nanoTime() - started) / 1_000_000L,
                    e.getClass().getSimpleName());
            throw new OpsMetricsUnavailableException("Prometheus 连接失败", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OpsMetricsUnavailableException("Prometheus 请求被中断", e);
        }
    }

    private static String queryString(Map<String, String> params) {
        if (params.isEmpty()) {
            return "";
        }
        StringJoiner joiner = new StringJoiner("&");
        for (Map.Entry<String, String> entry : params.entrySet()) {
            joiner.add(encodeQuery(entry.getKey()) + "=" + encodeQuery(entry.getValue()));
        }
        return "?" + joiner;
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodePath(String value) {
        return encodeQuery(value);
    }
}
