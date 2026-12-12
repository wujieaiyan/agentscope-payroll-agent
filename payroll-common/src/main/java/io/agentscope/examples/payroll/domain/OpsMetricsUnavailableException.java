package io.agentscope.examples.payroll.domain;

/** 监控数据源连接失败或超时（HTTP 503）；对外不暴露数据源地址。 */
public final class OpsMetricsUnavailableException extends RuntimeException {

    public OpsMetricsUnavailableException(String message) {
        super(message);
    }

    public OpsMetricsUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
