package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 入库任务（kb_ingest_task）与任务日志（kb_task_log）的语句边界。
 *
 * <p>行记录只承载原始列（任务类型/状态保持字符串）；枚举解析、limit 收敛、错误码默认值
 * 与消息截断都留在 {@code KbTaskStore}。
 */
public interface KbTaskMapper {

    record TaskRow(
            long taskId,
            long seriesId,
            Long documentId,
            String taskType,
            String taskStatus,
            int progress,
            String stage,
            int retryCount,
            Long retryOfTaskId,
            Long configVersionId,
            String idempotencyKey,
            String payload,
            String failedItems,
            String errorCode,
            String errorMessage,
            long operatorId,
            Instant startedAt,
            Instant finishedAt,
            Instant createdAt,
            Instant updatedAt) {}

    record TaskLogRow(
            long logId,
            long taskId,
            String stage,
            String logLevel,
            String message,
            Integer costMs,
            Instant createdAt) {}

    /** 入库任务 INSERT 的自增主键回填载体。 */
    class TaskInsert {
        private Long taskId;
        private final long seriesId;
        private final Long documentId;
        private final String taskType;
        private final String taskStatus;
        private final int progress;
        private final String stage;
        private final int retryCount;
        private final Long retryOfTaskId;
        private final Long configVersionId;
        private final String idempotencyKey;
        private final String payload;
        private final long operatorId;
        private final Instant createdAt;
        private final Instant updatedAt;

        public TaskInsert(
                long seriesId,
                Long documentId,
                String taskType,
                String taskStatus,
                int progress,
                String stage,
                int retryCount,
                Long retryOfTaskId,
                Long configVersionId,
                String idempotencyKey,
                String payload,
                long operatorId,
                Instant createdAt,
                Instant updatedAt) {
            this.seriesId = seriesId;
            this.documentId = documentId;
            this.taskType = taskType;
            this.taskStatus = taskStatus;
            this.progress = progress;
            this.stage = stage;
            this.retryCount = retryCount;
            this.retryOfTaskId = retryOfTaskId;
            this.configVersionId = configVersionId;
            this.idempotencyKey = idempotencyKey;
            this.payload = payload;
            this.operatorId = operatorId;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public Long getTaskId() {
            return taskId;
        }

        public void setTaskId(Long taskId) {
            this.taskId = taskId;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public Long getDocumentId() {
            return documentId;
        }

        public String getTaskType() {
            return taskType;
        }

        public String getTaskStatus() {
            return taskStatus;
        }

        public int getProgress() {
            return progress;
        }

        public String getStage() {
            return stage;
        }

        public int getRetryCount() {
            return retryCount;
        }

        public Long getRetryOfTaskId() {
            return retryOfTaskId;
        }

        public Long getConfigVersionId() {
            return configVersionId;
        }

        public String getIdempotencyKey() {
            return idempotencyKey;
        }

        public String getPayload() {
            return payload;
        }

        public long getOperatorId() {
            return operatorId;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public Instant getUpdatedAt() {
            return updatedAt;
        }
    }

    int insert(TaskInsert row);

    TaskRow findById(@Param("taskId") long taskId);

    List<TaskRow> findBySeries(
            @Param("seriesId") long seriesId,
            @Param("status") String status,
            @Param("type") String type,
            @Param("limit") int limit);

    List<TaskRow> findByDocument(
            @Param("documentId") long documentId, @Param("limit") int limit);

    List<TaskRow> findActiveTasks(@Param("limit") int limit);

    long countActiveByDocument(@Param("documentId") long documentId);

    int markRunning(
            @Param("taskId") long taskId,
            @Param("stage") String stage,
            @Param("progress") int progress,
            @Param("startedAt") Instant startedAt,
            @Param("updatedAt") Instant updatedAt);

    int updateProgress(
            @Param("taskId") long taskId,
            @Param("stage") String stage,
            @Param("progress") int progress,
            @Param("updatedAt") Instant updatedAt);

    int markSucceeded(
            @Param("taskId") long taskId,
            @Param("finishedAt") Instant finishedAt,
            @Param("updatedAt") Instant updatedAt);

    int markFailed(
            @Param("taskId") long taskId,
            @Param("errorCode") String errorCode,
            @Param("errorMessage") String errorMessage,
            @Param("failedItems") String failedItems,
            @Param("finishedAt") Instant finishedAt,
            @Param("updatedAt") Instant updatedAt);

    int markCanceled(
            @Param("taskId") long taskId,
            @Param("finishedAt") Instant finishedAt,
            @Param("updatedAt") Instant updatedAt);

    int requestCancel(@Param("taskId") long taskId, @Param("updatedAt") Instant updatedAt);

    String findStatus(@Param("taskId") long taskId);

    int appendLog(
            @Param("taskId") long taskId,
            @Param("stage") String stage,
            @Param("level") String level,
            @Param("message") String message,
            @Param("costMs") Integer costMs,
            @Param("createdAt") Instant createdAt);

    List<TaskLogRow> findLogs(@Param("taskId") long taskId, @Param("limit") int limit);

    int deleteLogsBySeries(@Param("seriesId") long seriesId);

    int deleteBySeries(@Param("seriesId") long seriesId);
}
