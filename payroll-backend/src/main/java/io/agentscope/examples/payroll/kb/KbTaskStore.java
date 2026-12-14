package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbTaskMapper;
import io.agentscope.examples.payroll.db.mapper.KbTaskMapper.TaskInsert;
import io.agentscope.examples.payroll.db.mapper.KbTaskMapper.TaskLogRow;
import io.agentscope.examples.payroll.db.mapper.KbTaskMapper.TaskRow;
import io.agentscope.examples.payroll.kb.KbEnums.TaskStatus;
import io.agentscope.examples.payroll.kb.KbEnums.TaskType;
import io.agentscope.examples.payroll.kb.KbModels.IngestTask;
import io.agentscope.examples.payroll.kb.KbModels.TaskLog;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_ingest_task 与 kb_task_log 的 MyBatis 存储；limit 收敛、错误码默认值与截断留在本类。 */
@Repository
public class KbTaskStore {

    private final KbTaskMapper mapper;

    public KbTaskStore(KbTaskMapper mapper) {
        this.mapper = mapper;
    }

    public IngestTask insert(IngestTask draft) {
        Instant now = Instant.now();
        TaskInsert row =
                new TaskInsert(
                        draft.seriesId(),
                        draft.documentId(),
                        draft.type().name(),
                        draft.status().name(),
                        draft.progress(),
                        draft.stage(),
                        draft.retryCount(),
                        draft.retryOfTaskId(),
                        draft.configVersionId(),
                        draft.idempotencyKey(),
                        draft.payload(),
                        draft.operatorId(),
                        now,
                        now);
        try {
            mapper.insert(row);
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建入库任务失败：" + e.getMessage(), e);
        }
        return findById(row.getTaskId()).orElseThrow();
    }

    public Optional<IngestTask> findById(long taskId) {
        try {
            return Optional.ofNullable(mapper.findById(taskId)).map(KbTaskStore::toTask);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询入库任务失败：" + e.getMessage(), e);
        }
    }

    public List<IngestTask> findBySeries(
            long seriesId, TaskStatus status, TaskType type, int limit) {
        String statusName = status == null ? null : status.name();
        String typeName = type == null ? null : type.name();
        int bounded = Math.max(1, Math.min(limit, 500));
        try {
            return mapper.findBySeries(seriesId, statusName, typeName, bounded).stream()
                    .map(KbTaskStore::toTask)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询入库任务失败：" + e.getMessage(), e);
        }
    }

    public List<IngestTask> findByDocument(long documentId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        try {
            return mapper.findByDocument(documentId, bounded).stream()
                    .map(KbTaskStore::toTask)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询入库任务失败：" + e.getMessage(), e);
        }
    }

    public Optional<IngestTask> findLatestByDocument(long documentId) {
        List<IngestTask> tasks = findByDocument(documentId, 1);
        return tasks.isEmpty() ? Optional.empty() : Optional.of(tasks.get(0));
    }

    /** 启动恢复用：列出全部未完成任务，同一文档按任务号升序。 */
    public List<IngestTask> findActiveTasks(int limit) {
        int bounded = Math.max(1, Math.min(limit, 2000));
        try {
            return mapper.findActiveTasks(bounded).stream()
                    .map(KbTaskStore::toTask)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询未完成入库任务失败：" + e.getMessage(), e);
        }
    }

    public boolean hasActiveTask(long documentId) {
        try {
            return mapper.countActiveByDocument(documentId) > 0;
        } catch (DataAccessException e) {
            throw new IllegalStateException("校验入库任务失败：" + e.getMessage(), e);
        }
    }

    public int markRunning(long taskId, String stage, int progress) {
        try {
            return mapper.markRunning(taskId, stage, progress, Instant.now(), Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新入库任务失败：" + e.getMessage(), e);
        }
    }

    public void updateProgress(long taskId, String stage, int progress) {
        try {
            mapper.updateProgress(taskId, stage, progress, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新入库任务失败：" + e.getMessage(), e);
        }
    }

    public void markSucceeded(long taskId) {
        try {
            mapper.markSucceeded(taskId, Instant.now(), Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新入库任务失败：" + e.getMessage(), e);
        }
    }

    public void markFailed(long taskId, String errorCode, String errorMessage, String failedItems) {
        String code = errorCode == null ? "INGEST_FAILED" : errorCode;
        try {
            mapper.markFailed(
                    taskId,
                    code,
                    truncate(errorMessage, 500),
                    failedItems,
                    Instant.now(),
                    Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新入库任务失败：" + e.getMessage(), e);
        }
    }

    public void markCanceled(long taskId) {
        try {
            mapper.markCanceled(taskId, Instant.now(), Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新入库任务失败：" + e.getMessage(), e);
        }
    }

    public int requestCancel(long taskId) {
        try {
            return mapper.requestCancel(taskId, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新入库任务失败：" + e.getMessage(), e);
        }
    }

    public boolean cancelRequested(long taskId) {
        try {
            String status = mapper.findStatus(taskId);
            return status == null || "CANCELING".equals(status) || "CANCELED".equals(status);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询入库任务失败：" + e.getMessage(), e);
        }
    }

    public void appendLog(long taskId, String stage, String level, String message, Integer costMs) {
        String levelValue = level == null ? "INFO" : level;
        try {
            mapper.appendLog(
                    taskId, stage, levelValue, truncate(message, 1000), costMs, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("写入任务日志失败：" + e.getMessage(), e);
        }
    }

    public List<TaskLog> findLogs(long taskId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 1000));
        try {
            return mapper.findLogs(taskId, bounded).stream()
                    .map(KbTaskStore::toLog)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询任务日志失败：" + e.getMessage(), e);
        }
    }

    public void deleteBySeries(long seriesId) {
        try {
            mapper.deleteLogsBySeries(seriesId);
            mapper.deleteBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理入库任务失败：" + e.getMessage(), e);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static IngestTask toTask(TaskRow row) {
        return new IngestTask(
                row.taskId(),
                row.seriesId(),
                row.documentId(),
                TaskType.parse(row.taskType(), TaskType.INGEST),
                TaskStatus.parse(row.taskStatus(), TaskStatus.QUEUED),
                row.progress(),
                row.stage(),
                row.retryCount(),
                row.retryOfTaskId(),
                row.configVersionId(),
                row.idempotencyKey(),
                row.payload(),
                row.failedItems(),
                row.errorCode(),
                row.errorMessage(),
                row.operatorId(),
                row.startedAt(),
                row.finishedAt(),
                row.createdAt(),
                row.updatedAt());
    }

    private static TaskLog toLog(TaskLogRow row) {
        return new TaskLog(
                row.logId(),
                row.taskId(),
                row.stage(),
                row.logLevel(),
                row.message(),
                row.costMs(),
                row.createdAt());
    }
}
