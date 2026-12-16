package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.jobs.JobLeases;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.EsSyncRow;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * ES 索引补偿 worker：固定延迟轮询到期行，经 {@code kb.es-sync} 任务租约保证集群单节点执行。
 * 单轮按 {@code batch-size} 处理；每行执行前续租，续租失败立即中止；全局瞬时故障提前结束本批。
 */
@Component
public class KbEsSyncWorker {

    private static final Logger log = LoggerFactory.getLogger(KbEsSyncWorker.class);

    private final KbEsSyncStore syncStore;
    private final KbEsSyncService syncService;
    private final KbEsSyncSettings settings;
    private final JobLeases jobLeases;

    public KbEsSyncWorker(
            KbEsSyncStore syncStore,
            KbEsSyncService syncService,
            KbEsSyncSettings settings,
            JobLeases jobLeases) {
        this.syncStore = syncStore;
        this.syncService = syncService;
        this.settings = settings;
        this.jobLeases = jobLeases;
    }

    /** 调度入口：固定延迟触发，抢到 {@code kb.es-sync} 租约才执行。 */
    public void tick() {
        if (!settings.writesEnabled()) {
            return;
        }
        try {
            jobLeases.runIfAcquired("kb.es-sync", this::runOnce);
        } catch (RuntimeException e) {
            log.warn("[知识库][ES同步] worker 轮询异常：{}", e.getMessage());
        }
    }

    /** 单轮执行：冷却再入队 → 清理历史行 → 逐行认领执行 → 刷新指标。 */
    public void runOnce(JobLeases.Lease lease) {
        if (!settings.writesEnabled()) {
            return;
        }
        Instant now = Instant.now();
        try {
            int requeued =
                    syncStore.requeueTransientFailedBefore(
                            null,
                            now.minus(Duration.ofMinutes(settings.failedRetryMinutes())),
                            now);
            if (requeued > 0) {
                log.info("[知识库][ES同步] 冷却期已过的瞬时失败行重新入队：count={}", requeued);
            }
        } catch (RuntimeException e) {
            log.warn("[知识库][ES同步] 重排瞬时失败行异常：{}", e.getMessage());
        }
        try {
            int cleaned = syncService.cleanupSynced(now);
            if (cleaned > 0) {
                log.info("[知识库][ES同步] 清理过期 SYNCED 行：count={}", cleaned);
            }
        } catch (RuntimeException e) {
            log.warn("[知识库][ES同步] 清理历史行异常：{}", e.getMessage());
        }
        List<EsSyncRow> due;
        try {
            due = syncStore.findDue(Instant.now(), settings.batchSize());
        } catch (RuntimeException e) {
            log.warn("[知识库][ES同步] 查询到期行异常：{}", e.getMessage());
            syncService.refreshGauges();
            return;
        }
        for (EsSyncRow row : due) {
            if (!lease.renew()) {
                log.warn("[知识库][ES同步] 任务租约丢失，中止本批：processedSeries={}", row.seriesId());
                break;
            }
            boolean continueBatch;
            try {
                continueBatch = syncService.processDueRow(row);
            } catch (RuntimeException e) {
                log.warn(
                        "[知识库][ES同步] 执行同步行异常：seriesId={}，documentId={}，原因={}",
                        row.seriesId(),
                        row.documentId(),
                        e.getMessage());
                continueBatch = false;
            }
            if (!continueBatch) {
                break;
            }
        }
        syncService.refreshGauges();
    }
}
