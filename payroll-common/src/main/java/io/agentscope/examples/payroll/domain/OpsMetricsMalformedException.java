package io.agentscope.examples.payroll.domain;

/** 监控数据源返回非 2xx 或无法解析的响应（HTTP 502）。 */
public final class OpsMetricsMalformedException extends RuntimeException {

    public OpsMetricsMalformedException(String message) {
        super(message);
    }

    public OpsMetricsMalformedException(String message, Throwable cause) {
        super(message, cause);
    }
}
