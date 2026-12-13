package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code skill_data_state} 的语句边界。时间戳入参由调用方换算，
 * mapper 只负责列与方言（upsert 走 {@code ON DUPLICATE KEY UPDATE}）。
 */
public interface SkillDataStateMapper {

    record SkillDataStateRow(
            String skillId,
            String status,
            long sizeBytes,
            Integer exitCode,
            long startedAt,
            long finishedAt,
            String message,
            LocalDateTime observedAt) {}

    SkillDataStateRow find(@Param("skillId") String skillId);

    List<SkillDataStateRow> findAll();

    List<SkillDataStateRow> pendingBefore(
            @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    int upsert(
            @Param("skillId") String skillId,
            @Param("status") String status,
            @Param("sizeBytes") long sizeBytes,
            @Param("exitCode") Integer exitCode,
            @Param("startedAt") long startedAt,
            @Param("finishedAt") long finishedAt,
            @Param("message") String message,
            @Param("observedAt") LocalDateTime observedAt);

    int delete(@Param("skillId") String skillId);
}
