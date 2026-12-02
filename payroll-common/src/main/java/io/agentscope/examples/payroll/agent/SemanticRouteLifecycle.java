package io.agentscope.examples.payroll.agent;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 语义路由生命周期：DISABLED / READY / DEGRADED，启动失败后按退避探测自愈。
 *
 * <p>重建走单飞（同一进程内只允许一个重建），重建期间旧实例继续服务；成功后原子替换并关闭旧实例。
 * 不持有分布式锁：指纹索引名让跨实例重建天然幂等，旧索引由离线维护任务回收。
 */
public final class SemanticRouteLifecycle implements RouteIntentClassifier, AutoCloseable {

    public enum State {
        DISABLED,
        READY,
        DEGRADED
    }

    public interface Factory extends Supplier<SemanticRouteClassifier> {
    }

    private static final Logger log = LoggerFactory.getLogger(SemanticRouteLifecycle.class);
    private static final long MAX_PROBE_DELAY_MS = 300_000L;

    private final Factory factory;
    private final boolean autoRecover;
    private final long probeIntervalMs;
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private final AtomicBoolean rebuilding = new AtomicBoolean();
    private final AtomicBoolean probeScheduled = new AtomicBoolean();

    private volatile SemanticRouteClassifier current;
    private volatile State state = State.DISABLED;
    private volatile int consecutiveFailures;
    private volatile String lastReason = "";
    private volatile boolean closed;

    public SemanticRouteLifecycle(Factory factory, boolean autoRecover, int probeIntervalMs) {
        this(factory, autoRecover, probeIntervalMs, null);
    }

    /** 测试可注入调度器；生产传 null 时创建单线程守护调度器。 */
    SemanticRouteLifecycle(
            Factory factory,
            boolean autoRecover,
            int probeIntervalMs,
            ScheduledExecutorService scheduler) {
        this.factory = factory;
        this.autoRecover = autoRecover;
        this.probeIntervalMs = Math.max(1000, probeIntervalMs);
        this.ownsScheduler = scheduler == null;
        this.scheduler =
                scheduler == null
                        ? Executors.newSingleThreadScheduledExecutor(
                                runnable -> {
                                    Thread thread = new Thread(runnable, "semantic-route-probe");
                                    thread.setDaemon(true);
                                    return thread;
                                })
                        : scheduler;
        initialize();
    }

    private void initialize() {
        SemanticRouteClassifier initial = build();
        if (initial != null && initial.ready()) {
            current = initial;
            state = State.READY;
            log.info(
                    "[知识库][语义] 生命周期就绪：指纹={}，digest={}，阈值={}",
                    initial.seedFingerprint(),
                    initial.modelDigest(),
                    initial.thresholdVersion());
            return;
        }
        if (initial != null) {
            initial.close();
            lastReason = initial.unavailableCode();
        }
        if (!autoRecover || permanent(lastReason)) {
            state = State.DISABLED;
            log.warn("[知识库][语义] 初始化失败且不可自动恢复，保持关闭：{}", lastReason);
            return;
        }
        state = State.DEGRADED;
        consecutiveFailures = 1;
        log.warn("[知识库][语义] 初始化失败，进入 DEGRADED，后台探测：{}", lastReason);
        scheduleNextProbe();
    }

    /** 启动失败后由调度器调用；测试可直接调用以确定性推进状态机。 */
    boolean probeOnce() {
        if (closed || !autoRecover) {
            return false;
        }
        if (!rebuilding.compareAndSet(false, true)) {
            log.debug("[知识库][语义] 已有重建在途，跳过本次探测");
            return false;
        }
        try {
            SemanticRouteClassifier next = build();
            if (next != null && next.ready()) {
                SemanticRouteClassifier previous = current;
                current = next;
                state = State.READY;
                consecutiveFailures = 0;
                lastReason = "";
                if (previous != null && previous != next) {
                    previous.close();
                }
                log.info(
                        "[知识库][语义] 自愈完成，恢复 READY：指纹={}，digest={}，阈值={}",
                        next.seedFingerprint(),
                        next.modelDigest(),
                        next.thresholdVersion());
                return true;
            }
            if (next != null) {
                lastReason = next.unavailableCode();
                next.close();
            }
            consecutiveFailures++;
            if (current == null || !current.ready()) {
                current = null;
                state = permanent(lastReason) ? State.DISABLED : State.DEGRADED;
            }
            log.warn(
                    "[知识库][语义] 探测失败（连续 {} 次）：{}",
                    consecutiveFailures,
                    lastReason.isEmpty() ? "未就绪" : lastReason);
            return false;
        } catch (RuntimeException e) {
            consecutiveFailures++;
            if (current == null || !current.ready()) {
                current = null;
                state = State.DEGRADED;
            }
            lastReason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("[知识库][语义] 探测异常：{}", lastReason);
            return false;
        } finally {
            rebuilding.set(false);
            scheduleNextProbe();
        }
    }

    /** 主动重建：READY 状态下后台重建，期间旧实例继续服务（供运维与重建风暴测试使用）。 */
    public void reload() {
        if (closed || !autoRecover) {
            return;
        }
        try {
            scheduler.execute(this::probeOnce);
        } catch (RuntimeException e) {
            log.debug("[知识库][语义] 调度重建失败：{}", e.getMessage());
        }
    }

    /** 配置/资源类失败重试不会改变结果，直接关闭，避免无意义探测。 */
    private static boolean permanent(String reason) {
        return SemanticRouteClassifier.REASON_DISABLED.equals(reason)
                || SemanticRouteClassifier.REASON_SEED_FAILED.equals(reason)
                || SemanticRouteClassifier.REASON_THRESHOLDS_MISMATCH.equals(reason)
                || SemanticRouteClassifier.REASON_THRESHOLDS_INVALID.equals(reason);
    }

    private SemanticRouteClassifier build() {        try {
            return factory.get();
        } catch (RuntimeException e) {
            lastReason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("[知识库][语义] 构建语义路由实例失败：{}", lastReason);
            return null;
        }
    }

    private void scheduleNextProbe() {
        if (!autoRecover || closed || state != State.DEGRADED) {
            return;
        }
        if (!probeScheduled.compareAndSet(false, true)) {
            return;
        }
        long delay = Math.min(probeIntervalMs << Math.min(consecutiveFailures, 6), MAX_PROBE_DELAY_MS);
        try {
            scheduler.schedule(
                    () -> {
                        probeScheduled.set(false);
                        probeOnce();
                    },
                    delay,
                    TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            probeScheduled.set(false);
            log.debug("[知识库][语义] 调度探测失败：{}", e.getMessage());
        }
    }

    @Override
    public boolean ready() {
        SemanticRouteClassifier classifier = current;
        return state == State.READY && classifier != null && classifier.ready();
    }

    @Override
    public SemanticRouteClassifier.Decision classify(String question) {
        SemanticRouteClassifier classifier = current;
        if (classifier == null) {
            return SemanticRouteClassifier.Decision.unavailable(
                    lastReason.isEmpty() ? "语义路由未就绪" : lastReason,
                    lastReason.isEmpty()
                            ? SemanticRouteClassifier.REASON_NOT_READY
                            : lastReason);
        }
        return classifier.classify(question);
    }

    public State state() {
        return state;
    }

    public SemanticRouteClassifier current() {
        return current;
    }

    public String lastReason() {
        return lastReason;
    }

    public int consecutiveFailures() {
        return consecutiveFailures;
    }

    public boolean autoRecover() {
        return autoRecover;
    }

    @Override
    public void close() {
        closed = true;
        if (ownsScheduler) {
            scheduler.shutdownNow();
        }
        SemanticRouteClassifier classifier = current;
        current = null;
        state = State.DISABLED;
        if (classifier != null) {
            classifier.close();
        }
    }
}
