package io.agentscope.examples.payroll.ops;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 运行监控数据源配置；启用时地址必填且必须是 http/https，超时与点数在构造期校验。 */
@Component
public class OpsMetricsProperties {

    private final boolean enabled;
    private final String prometheusUrl;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxPoints;
    private final String bearerToken;

    public OpsMetricsProperties(
            @Value("${payroll.ops.metrics.enabled:false}") boolean enabled,
            @Value("${payroll.ops.metrics.prometheus-url:}") String prometheusUrl,
            @Value("${payroll.ops.metrics.connect-timeout-ms:1000}") long connectTimeoutMs,
            @Value("${payroll.ops.metrics.request-timeout-ms:2500}") long requestTimeoutMs,
            @Value("${payroll.ops.metrics.max-points:3000}") int maxPoints,
            @Value("${payroll.ops.metrics.bearer-token:}") String bearerToken) {
        this.enabled = enabled;
        this.prometheusUrl = normalize(prometheusUrl, enabled);
        this.connectTimeout = millis(connectTimeoutMs, 50, 10_000, "connect-timeout-ms");
        this.requestTimeout = millis(requestTimeoutMs, 100, 60_000, "request-timeout-ms");
        this.maxPoints = Math.min(50_000, Math.max(50, maxPoints));
        this.bearerToken = bearerToken == null || bearerToken.isBlank() ? null : bearerToken.trim();
    }

    public boolean enabled() {
        return enabled;
    }

    /** 已去掉末尾斜杠的基地址；未启用时可能为空串。 */
    public String prometheusUrl() {
        return prometheusUrl;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public int maxPoints() {
        return maxPoints;
    }

    /** 仅用于请求头，调用方不得写日志或回显。 */
    public String bearerToken() {
        return bearerToken;
    }

    private static String normalize(String raw, boolean enabled) {
        String value = raw == null ? "" : raw.trim();
        if (value.endsWith("/")) {
            value = value.replaceAll("/+$", "");
        }
        if (!enabled) {
            return value;
        }
        if (value.isEmpty()) {
            throw new IllegalStateException(
                    "payroll.ops.metrics.prometheus-url 未配置，启用运行监控时必须提供 Prometheus 地址");
        }
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("payroll.ops.metrics.prometheus-url 不是合法 URL", e);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                || uri.getHost() == null
                || uri.getHost().isBlank()) {
            throw new IllegalStateException(
                    "payroll.ops.metrics.prometheus-url 只支持 http/https 且必须包含主机名");
        }
        return value;
    }

    private static Duration millis(long value, long min, long max, String name) {
        if (value < min || value > max) {
            throw new IllegalStateException(
                    "payroll.ops.metrics." + name + " 超出允许范围 [" + min + ", " + max + "]");
        }
        return Duration.ofMillis(value);
    }
}
