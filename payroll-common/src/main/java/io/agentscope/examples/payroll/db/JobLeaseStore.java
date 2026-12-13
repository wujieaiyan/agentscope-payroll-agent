package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.JobLeaseMapper;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * 启动任务与周期任务的数据库租约（{@code job_lease}）。
 *
 * <p>所有时间表达式都在 SQL 内取数据库时钟，Java 只传 TTL 秒数，避免各节点 JVM 时钟偏移
 * 影响互斥窗口；SQL 由 {@link JobLeaseMapper} 承载。
 */
public final class JobLeaseStore {

    private final JobLeaseMapper mapper;

    public JobLeaseStore(JobLeaseMapper mapper) {
        this.mapper = mapper;
    }

    public record LeaseRow(
            String jobName, String owner, LocalDateTime acquiredAt, LocalDateTime expiresAt) {}

    /** 申请：过期行直接接管；无行则插入。主键冲突视为未抢到。 */
    public boolean tryAcquire(String jobName, String owner, int ttlSeconds) {
        int ttl = Math.max(1, ttlSeconds);
        if (mapper.takeover(jobName, owner, ttl) > 0) {
            return true;
        }
        try {
            mapper.insert(jobName, owner, ttl);
            return true;
        } catch (DataIntegrityViolationException e) {
            return false;
        }
    }

    /** 续租；影响行数为 0 表示租约已被其他节点接管。 */
    public boolean renew(String jobName, String owner, int ttlSeconds) {
        return mapper.renew(jobName, owner, Math.max(1, ttlSeconds)) > 0;
    }

    /** 释放：置为过去的过期时间，立即可被接管，同时保留行便于排查。 */
    public void release(String jobName, String owner) {
        mapper.release(jobName, owner);
    }

    public Optional<LeaseRow> find(String jobName) {
        return Optional.ofNullable(mapper.find(jobName));
    }
}
