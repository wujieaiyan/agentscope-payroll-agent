package io.agentscope.examples.payroll.db.mapper;

import io.agentscope.examples.payroll.db.JobLeaseStore.LeaseRow;
import org.apache.ibatis.annotations.Param;

/**
 * 任务租约的单语句读写：过期判定与 TTL 全部在 SQL 内取数据库时钟，
 * Java 侧只传 TTL 秒数，节点时钟偏移不参与互斥窗口。
 */
public interface JobLeaseMapper {

    /** 接管过期行；影响行数为 0 表示尚未过期。 */
    int takeover(
            @Param("jobName") String jobName,
            @Param("owner") String owner,
            @Param("ttlSeconds") int ttlSeconds);

    /** 新建租约；主键冲突由调用方按异常类型判定为「未抢到」。 */
    int insert(
            @Param("jobName") String jobName,
            @Param("owner") String owner,
            @Param("ttlSeconds") int ttlSeconds);

    int renew(
            @Param("jobName") String jobName,
            @Param("owner") String owner,
            @Param("ttlSeconds") int ttlSeconds);

    int release(@Param("jobName") String jobName, @Param("owner") String owner);

    LeaseRow find(@Param("jobName") String jobName);
}
