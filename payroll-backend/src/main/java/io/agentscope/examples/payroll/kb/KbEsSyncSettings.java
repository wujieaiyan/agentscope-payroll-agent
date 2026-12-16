package io.agentscope.examples.payroll.kb;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** ES 索引补偿配置（payroll.kb.es-sync.*），阈值语义见规格 §5.7。 */
@Component
public class KbEsSyncSettings {

    private final boolean esEnabled;
    private final boolean enabled;
    private final boolean asyncIngestEnabled;
    private final int pollIntervalSeconds;
    private final int batchSize;
    private final int leaseSeconds;
    private final int maxAttempts;
    private final int retryBaseSeconds;
    private final int retryMaxSeconds;
    private final int reconcileIntervalMinutes;
    private final int reconcileMaxSeries;
    private final int failedRetryMinutes;
    private final int syncedRetentionDays;

    public KbEsSyncSettings(
            @Value("${payroll.kb.es-enabled:false}") boolean esEnabled,
            @Value("${payroll.kb.es-sync.enabled:true}") boolean enabled,
            @Value("${payroll.kb.es-sync.async-ingest-enabled:false}")
                    boolean asyncIngestEnabled,
            @Value("${payroll.kb.es-sync.poll-interval-seconds:15}") int pollIntervalSeconds,
            @Value("${payroll.kb.es-sync.batch-size:20}") int batchSize,
            @Value("${payroll.kb.es-sync.lease-seconds:60}") int leaseSeconds,
            @Value("${payroll.kb.es-sync.max-attempts:8}") int maxAttempts,
            @Value("${payroll.kb.es-sync.retry-base-seconds:30}") int retryBaseSeconds,
            @Value("${payroll.kb.es-sync.retry-max-seconds:1800}") int retryMaxSeconds,
            @Value("${payroll.kb.es-sync.reconcile-interval-minutes:10}")
                    int reconcileIntervalMinutes,
            @Value("${payroll.kb.es-sync.reconcile-max-series:200}") int reconcileMaxSeries,
            @Value("${payroll.kb.es-sync.failed-retry-minutes:60}") int failedRetryMinutes,
            @Value("${payroll.kb.es-sync.synced-retention-days:7}") int syncedRetentionDays) {
        this.esEnabled = esEnabled;
        this.enabled = enabled;
        this.asyncIngestEnabled = asyncIngestEnabled;
        this.pollIntervalSeconds = Math.max(1, pollIntervalSeconds);
        this.batchSize = Math.max(1, batchSize);
        this.leaseSeconds = Math.max(1, leaseSeconds);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryBaseSeconds = Math.max(1, retryBaseSeconds);
        this.retryMaxSeconds = Math.max(this.retryBaseSeconds, retryMaxSeconds);
        this.reconcileIntervalMinutes = Math.max(0, reconcileIntervalMinutes);
        this.reconcileMaxSeries = Math.max(1, reconcileMaxSeries);
        this.failedRetryMinutes = Math.max(1, failedRetryMinutes);
        this.syncedRetentionDays = Math.max(0, syncedRetentionDays);
    }

    /** ES 启用且补偿总开关开启时才写同步表与执行补偿。 */
    public boolean writesEnabled() {
        return esEnabled && enabled;
    }

    public boolean esEnabled() {
        return esEnabled;
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean asyncIngestEnabled() {
        return asyncIngestEnabled;
    }

    public int pollIntervalSeconds() {
        return pollIntervalSeconds;
    }

    public int batchSize() {
        return batchSize;
    }

    public int leaseSeconds() {
        return leaseSeconds;
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    public int retryBaseSeconds() {
        return retryBaseSeconds;
    }

    public int retryMaxSeconds() {
        return retryMaxSeconds;
    }

    public int reconcileIntervalMinutes() {
        return reconcileIntervalMinutes;
    }

    public int reconcileMaxSeries() {
        return reconcileMaxSeries;
    }

    public int failedRetryMinutes() {
        return failedRetryMinutes;
    }

    public int syncedRetentionDays() {
        return syncedRetentionDays;
    }
}
