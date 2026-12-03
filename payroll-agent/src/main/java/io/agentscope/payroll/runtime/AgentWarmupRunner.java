package io.agentscope.payroll.runtime;

import io.agentscope.examples.payroll.agent.PayrollAgentFactory;
import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.service.PayrollEngine;
import io.agentscope.examples.payroll.skill.NacosAgentRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动预热：在线单兵智能体在首个真实请求前先建好共享 Team，避免第一个用户承担模型/技能装配延迟。
 *
 * <p>异步单线程执行，不阻塞启动；离线智能体与流水线智能体跳过（流水线按定义复用，不按智能体）。
 * 单个智能体失败只记指标与日志，不影响其他智能体与主流程。默认关闭，由
 * {@code payroll.agent.warmup.enabled} 打开。
 */
@Component
@ConditionalOnProperty(prefix = "payroll.agent.warmup", name = "enabled", havingValue = "true")
@Order(Ordered.LOWEST_PRECEDENCE)
public class AgentWarmupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentWarmupRunner.class);
    /** 默认预热数量，避免占满 64 项智能体缓存。 */
    private static final int DEFAULT_MAX = 8;
    /** 配置上限硬顶，超过按此值收敛。 */
    private static final int HARD_CAP = 32;

    private final PayrollEngine engine;
    private final NacosAgentRegistry agentRegistry;
    private final MeterRegistry meterRegistry;
    private final int max;

    public AgentWarmupRunner(
            PayrollEngine engine,
            NacosAgentRegistry agentRegistry,
            MeterRegistry meterRegistry,
            @Value("${payroll.agent.warmup.max:" + DEFAULT_MAX + "}") int max) {
        this.engine = engine;
        this.agentRegistry = agentRegistry;
        this.meterRegistry = meterRegistry;
        this.max = Math.max(0, Math.min(HARD_CAP, max));
    }

    @Override
    public void run(ApplicationArguments args) {
        if (max <= 0) {
            log.info("[预热] 最大数量为 0，跳过启动预热");
            return;
        }
        ExecutorService executor =
                Executors.newSingleThreadExecutor(
                        r -> {
                            Thread thread = new Thread(r, "agent-warmup");
                            thread.setDaemon(true);
                            return thread;
                        });
        executor.submit(this::warmup);
        executor.shutdown();
    }

    private void warmup() {
        long start = System.nanoTime();
        List<AgentDefinition> agents;
        try {
            agents = agentRegistry.list();
        } catch (RuntimeException e) {
            log.warn("[预热] 读取智能体清单失败，跳过启动预热：{}", e.getMessage());
            return;
        }
        List<AgentDefinition> targets = selectTargets(agents, max);
        if (targets.isEmpty()) {
            log.info("[预热] 无在线单兵智能体可预热");
            return;
        }
        int ok = 0;
        int failed = 0;
        for (AgentDefinition agent : targets) {
            long t0 = System.nanoTime();
            try {
                PayrollAgentFactory.sharedTeam(engine, agent);
                ok++;
                record("ok", System.nanoTime() - t0);
            } catch (Exception e) {
                failed++;
                record("error", System.nanoTime() - t0);
                log.warn("[预热] 智能体 {} 预热失败：{}", agent.id(), e.getMessage());
            }
        }
        log.info(
                "[预热] 完成：成功={}，失败={}，总耗时={}ms",
                ok,
                failed,
                (System.nanoTime() - start) / 1_000_000);
    }

    private void record(String result, long nanos) {
        meterRegistry.counter("payroll.agent.warmup", "result", result).increment();
        meterRegistry
                .timer("payroll.agent.warmup.duration", "result", result)
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    /** 只挑在线且非流水线智能体，按上限截断；流水线智能体按定义共用，预热无收益。 */
    static List<AgentDefinition> selectTargets(List<AgentDefinition> agents, int max) {
        return agents.stream()
                .filter(a -> AgentDefinition.STATUS_ONLINE.equals(a.status()))
                .filter(a -> !PayrollAgentFactory.isPipeline(a))
                .limit(max)
                .toList();
    }
}
