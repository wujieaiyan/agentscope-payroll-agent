package io.agentscope.examples.payroll.db.mapper;

/**
 * 只读健康探针：{@code SELECT 1} 由 MyBatis 语句超时兜底，连接取用与关闭交给会话管理。
 *
 * <p>两条语句的超时不同：liveness 用 1 秒，readiness 用 2 秒，与迁移前手写
 * {@code setQueryTimeout(1)} / {@code isValid(2)} 的口径一致。
 */
public interface HealthProbeMapper {

    Integer ping();

    Integer pingReadiness();
}
