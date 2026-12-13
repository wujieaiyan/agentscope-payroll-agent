package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code dev_tasks} 的单语句读写；依赖/产物/验收以 JSON 文本进出，由 store 负责序列化。
 *
 * <p>面板排序固定为 {@code priority DESC, row_id ASC}，与任务清单发布顺序一致。
 */
public interface DevTaskMapper {

    record TaskRow(
            long rowId,
            String planId,
            String taskId,
            String title,
            String role,
            String ownerAgent,
            int priority,
            String status,
            String dependsOnJson,
            String outputsJson,
            String acceptanceJson,
            String note,
            int attempt,
            String error,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {}

    int deleteByPlan(@Param("planId") String planId);

    int insert(
            @Param("planId") String planId,
            @Param("taskId") String taskId,
            @Param("title") String title,
            @Param("role") String role,
            @Param("ownerAgent") String ownerAgent,
            @Param("priority") int priority,
            @Param("status") String status,
            @Param("dependsOn") String dependsOn,
            @Param("outputs") String outputs,
            @Param("acceptance") String acceptance,
            @Param("note") String note,
            @Param("attempt") int attempt,
            @Param("error") String error,
            @Param("startedAt") LocalDateTime startedAt,
            @Param("finishedAt") LocalDateTime finishedAt,
            @Param("createdAt") LocalDateTime createdAt,
            @Param("updatedAt") LocalDateTime updatedAt);

    List<TaskRow> listByPlan(@Param("planId") String planId);

    TaskRow find(@Param("planId") String planId, @Param("taskId") String taskId);

    int updateStatus(
            @Param("planId") String planId,
            @Param("taskId") String taskId,
            @Param("status") String status,
            @Param("note") String note,
            @Param("updatedAt") LocalDateTime updatedAt);

    int assign(
            @Param("planId") String planId,
            @Param("taskId") String taskId,
            @Param("ownerAgent") String ownerAgent,
            @Param("updatedAt") LocalDateTime updatedAt);

    int start(
            @Param("planId") String planId,
            @Param("taskId") String taskId,
            @Param("status") String status,
            @Param("note") String note,
            @Param("startedAt") LocalDateTime startedAt,
            @Param("updatedAt") LocalDateTime updatedAt);

    int finish(
            @Param("planId") String planId,
            @Param("taskId") String taskId,
            @Param("status") String status,
            @Param("note") String note,
            @Param("error") String error,
            @Param("finishedAt") LocalDateTime finishedAt,
            @Param("updatedAt") LocalDateTime updatedAt);

    int retry(
            @Param("planId") String planId,
            @Param("taskId") String taskId,
            @Param("status") String status,
            @Param("note") String note,
            @Param("updatedAt") LocalDateTime updatedAt);

    int recoverInterrupted(
            @Param("status") String status,
            @Param("note") String note,
            @Param("error") String error,
            @Param("finishedAt") LocalDateTime finishedAt,
            @Param("updatedAt") LocalDateTime updatedAt,
            @Param("fromStatus") String fromStatus);
}
