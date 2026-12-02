package io.agentscope.payroll.runtime;

import io.agentscope.examples.payroll.prompt.PromptCatalog;
import io.agentscope.examples.payroll.prompt.PromptLibrary;
import io.agentscope.examples.payroll.prompt.PromptOverridePolicy;
import io.agentscope.examples.payroll.prompt.PromptOverrideStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 提示词覆盖快照刷新器（规格 G2）：复用技能目录失效的同一条轮询通道与间隔。
 *
 * <p>只在 {@link PromptOverridePolicy#enabled()} 时查库并起线程；关闭时把快照装成空 Map 一次，
 * 保证「默认配置 = 纯 classpath 基线」逐字节成立。刷新失败保留上一份快照，绝不把提示词清空。
 */
public final class PromptOverrideRefresher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PromptOverrideRefresher.class);

    private final PromptOverrideStore store;
    private final PromptOverridePolicy policy;
    private final long pollMillis;
    private final ScheduledExecutorService scheduler;

    /** 上一次成功安装的快照对应的目录指纹；未安装过时为 null。 */
    private volatile String lastFingerprint;

    public PromptOverrideRefresher(
            PromptOverrideStore store, PromptOverridePolicy policy, long pollMillis) {
        this.store = store;
        this.policy = policy;
        this.pollMillis = pollMillis;
        this.scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        runnable -> {
                            Thread thread = new Thread(runnable, "payroll-prompt-refresh");
                            thread.setDaemon(true);
                            return thread;
                        });
    }

    public void start() {
        if (!policy.enabled()) {
            // 默认关闭：清空一次快照即可，不必起线程，也不应因为库里有历史行而生效。
            PromptLibrary.installSnapshot(Map.of());
            log.info("[Prompt] 覆盖未启用，全部提示词走 classpath 基线");
            return;
        }
        refresh();
        if (pollMillis > 0) {
            scheduler.scheduleWithFixedDelay(
                    this::refreshQuietly, pollMillis, pollMillis, TimeUnit.MILLISECONDS);
        }
        log.info(
                "[Prompt] 覆盖已启用：实例={}，灰度={}，白名单={}",
                policy.instanceId(),
                policy.rollout().describe(),
                policy.tunableKeys());
    }

    /**
     * 检测指纹并在变化时重建快照。
     *
     * @return 本次是否替换了快照
     */
    public boolean refresh() {
        if (!policy.enabled()) {
            return false;
        }
        String fingerprint = store.fingerprint();
        if (fingerprint.equals(lastFingerprint)) {
            return false;
        }
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (PromptOverrideStore.Definition definition : store.definitions()) {
            String key = definition.key();
            if (!policy.shouldOverride(key)) {
                continue;
            }
            Optional<String> body = store.currentBody(key);
            if (body.isEmpty()) {
                continue;
            }
            snapshot.put(key, body.get());
            warnIfBaselineDrifted(definition);
        }
        PromptLibrary.installSnapshot(snapshot);
        lastFingerprint = fingerprint;
        log.info(
                "[Prompt] 快照已刷新：{} 个键生效（实例 {}）",
                snapshot.size(),
                policy.instanceId());
        return true;
    }

    /** 基线随代码发版变了、库里覆盖还在：只告警，不阻断——覆盖仍是运营显式选择的版本。 */
    private static void warnIfBaselineDrifted(PromptOverrideStore.Definition definition) {
        String recorded = definition.baselineHash();
        if (recorded == null || recorded.isBlank()) {
            return;
        }
        try {
            if (!PromptCatalog.baselineHash(definition.key()).equals(recorded)) {
                log.warn(
                        "[Prompt] 基线漂移：{} 的 classpath 正文已与覆盖创建时不同，建议复核或清除覆盖",
                        definition.key());
            }
        } catch (RuntimeException e) {
            log.warn("[Prompt] 基线漂移检查失败：{}（{}）", definition.key(), e.getMessage());
        }
    }

    private void refreshQuietly() {
        try {
            refresh();
        } catch (RuntimeException e) {
            log.warn("[Prompt] 快照刷新失败，保留上一份快照：{}", e.getMessage());
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
