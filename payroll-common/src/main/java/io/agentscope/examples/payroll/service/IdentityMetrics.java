package io.agentscope.examples.payroll.service;

import io.micrometer.core.instrument.Metrics;

/** 身份快照与摘要质量门的轻量指标；注册到全局表，名称供看板直接引用。 */
public final class IdentityMetrics {

    public static final String CLAIMS_REJECT = "payroll.identity.claims.reject";
    public static final String CLAIMS_MISSING = "payroll.identity.claims.missing";
    public static final String ANSWER_L0 = "payroll.identity.answer.l0";
    public static final String ANSWER_CACHE_SCOPE_USER = "payroll.answer.cache.scope.user";
    public static final String SUMMARY_REJECTED = "payroll.context.summary.rejected";

    private IdentityMetrics() {}

    /** runtime 收到的身份快照与请求不一致或签名不匹配，拒绝本轮。 */
    public static void claimsReject() {
        Metrics.globalRegistry.counter(CLAIMS_REJECT).increment();
    }

    /** 旧 Web/CLI 未携带身份快照，按降级旧行为处理。 */
    public static void claimsMissing() {
        Metrics.globalRegistry.counter(CLAIMS_MISSING).increment();
    }

    /** 答案缓存作用域已包含用户维度。 */
    public static void answerCacheScopeUser() {
        Metrics.globalRegistry.counter(ANSWER_CACHE_SCOPE_USER).increment();
    }

    /** 身份问答命中 L0，按绑定状态分桶观察。 */
    public static void answerL0(String bindingStatus) {
        Metrics.globalRegistry
                .counter(ANSWER_L0, "binding", bindingStatus == null ? "NONE" : bindingStatus)
                .increment();
    }

    /** 摘要未通过质量门，本轮放弃摘要改用丢弃最旧轮次。 */
    public static void summaryRejected() {
        Metrics.globalRegistry.counter(SUMMARY_REJECTED).increment();
    }
}
