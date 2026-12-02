package io.agentscope.examples.payroll.agent;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 语义路由指标：参与率、不可用率、延迟、margin 分布与原因归因。
 *
 * <p>全部为增量指标；不可用率用最近 200 轮滚动窗口，供开量看板判断是否达标。
 */
public final class SemanticRouteMetrics {

    public static final String ATTEMPTS = "payroll.router.semantic.attempts";
    public static final String REASON = "payroll.router.semantic.reason";
    public static final String LATENCY = "payroll.router.semantic.latency";
    public static final String MARGIN = "payroll.router.semantic.margin";
    public static final String UNAVAILABLE_RATIO = "payroll.router.semantic.unavailable_ratio";
    public static final String SHADOW_DROPPED = "payroll.router.semantic.shadow.dropped";

    private static final int WINDOW = 200;
    private static final Map<String, Counter> ATTEMPT_COUNTERS = new ConcurrentHashMap<>();
    private static final Map<String, Counter> REASON_COUNTERS = new ConcurrentHashMap<>();
    private static final Map<String, DistributionSummary> MARGINS = new ConcurrentHashMap<>();
    private static final Deque<Boolean> RECENT = new ArrayDeque<>();
    private static final Timer LATENCY_TIMER =
            Timer.builder(LATENCY)
                    .description("语义路由单轮判定耗时")
                    .publishPercentileHistogram()
                    .register(Metrics.globalRegistry);
    private static final AtomicBoolean GAUGE_READY = new AtomicBoolean();
    private static final Object HOLDER = new Object();

    private SemanticRouteMetrics() {}

    public static void record(SemanticRouteClassifier.Decision decision, long elapsedMs) {
        if (decision == null) {
            return;
        }
        ensureGauge();
        String outcome = outcome(decision);
        ATTEMPT_COUNTERS.computeIfAbsent(
                        outcome + "|" + decision.label(),
                        key ->
                                Counter.builder(ATTEMPTS)
                                        .description("语义路由判定次数")
                                        .tag("outcome", outcome)
                                        .tag("label", decision.label())
                                        .register(Metrics.globalRegistry))
                .increment();
        String reason =
                decision.reasonCode() == null || decision.reasonCode().isBlank()
                        ? "unknown"
                        : decision.reasonCode();
        REASON_COUNTERS.computeIfAbsent(
                        reason,
                        key ->
                                Counter.builder(REASON)
                                        .description("语义路由原因计数")
                                        .tag("reason", key)
                                        .register(Metrics.globalRegistry))
                .increment();
        if (!SemanticRouteClassifier.LABEL_UNAVAILABLE.equals(decision.label())) {
            MARGINS.computeIfAbsent(
                            decision.label(),
                            key ->
                                    DistributionSummary.builder(MARGIN)
                                            .description("语义 top1 与 top2 分差")
                                            .tag("label", key)
                                            .publishPercentileHistogram()
                                            .register(Metrics.globalRegistry))
                    .record(Math.max(0D, decision.margin()));
        }
        if (elapsedMs >= 0) {
            LATENCY_TIMER.record(Duration.ofMillis(elapsedMs));
        }
        synchronized (RECENT) {
            RECENT.addLast(decision.confident() || !SemanticRouteClassifier.LABEL_UNAVAILABLE.equals(decision.label()) ? Boolean.FALSE : Boolean.TRUE);
            while (RECENT.size() > WINDOW) {
                RECENT.removeFirst();
            }
        }
    }

    /** 影子队列丢弃计数：队列满说明采样或写入过慢，需要调低采样率。 */
    public static void shadowDropped() {
        Counter.builder(SHADOW_DROPPED)
                .description("影子事件队列溢出丢弃数")
                .register(Metrics.globalRegistry)
                .increment();
    }

    public static double unavailableRatio() {
        synchronized (RECENT) {
            if (RECENT.isEmpty()) {
                return 0D;
            }
            long unavailable = RECENT.stream().filter(Boolean::booleanValue).count();
            return (double) unavailable / RECENT.size();
        }
    }

    private static String outcome(SemanticRouteClassifier.Decision decision) {
        if (SemanticRouteClassifier.LABEL_UNAVAILABLE.equals(decision.label())) {
            return "unavailable";
        }
        return decision.confident() ? "confident" : "uncertain";
    }

    private static void ensureGauge() {
        if (GAUGE_READY.compareAndSet(false, true)) {
            Gauge.builder(UNAVAILABLE_RATIO, HOLDER, ignored -> unavailableRatio())
                    .description("最近 200 轮语义不可用占比")
                    .register(Metrics.globalRegistry);
        }
    }

    /** 测试隔离：清空滚动窗口，避免跨用例相互影响。 */
    static void resetWindow() {
        synchronized (RECENT) {
            RECENT.clear();
        }
    }
}
