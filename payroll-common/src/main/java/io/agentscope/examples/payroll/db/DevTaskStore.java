package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.db.mapper.DevTaskMapper;
import io.agentscope.examples.payroll.db.mapper.DevTaskMapper.TaskRow;
import io.agentscope.examples.payroll.devteam.DevTask;
import io.agentscope.examples.payroll.devteam.DevTaskStatus;
import io.agentscope.examples.payroll.domain.PayrollException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 研发任务面板存储（P0-7）：按计划整体替换、按任务更新状态与负责人。
 *
 * <p>{@code (plan_id, task_id)} 唯一，重复发布同一计划先删后插，保证面板与
 * {@code tasks.json} 一致；依赖/产物/验收以 JSON 数组落库，数据库仍是唯一事实源。
 */
public class DevTaskStore {

    private static final int MAX_PLAN_ID = 64;
    private static final int MAX_TASK_ID = 64;
    private static final int MAX_TITLE = 200;
    private static final int MAX_ROLE = 64;
    private static final int MAX_OWNER = 128;
    private static final int MAX_NOTE = 500;
    private static final int MAX_ITEMS = 64;
    private static final int MAX_ITEM_LENGTH = 500;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final DevTaskMapper mapper;

    public DevTaskStore(DevTaskMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 整体替换一个计划的任务清单；先删后插必须同事务，READ_COMMITTED 与迁移前
     * H2 默认隔离级别一致。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<DevTask> replacePlan(String planId, List<DevTask> tasks) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        List<DevTask> values = tasks == null ? List.of() : tasks;
        for (DevTask task : values) {
            requireTask(task);
        }
        LocalDateTime now = LocalDateTime.now();
        mapper.deleteByPlan(plan);
        for (DevTask task : values) {
            mapper.insert(
                    plan,
                    task.taskId(),
                    trimTo(task.title(), MAX_TITLE),
                    trimTo(task.role(), MAX_ROLE),
                    trimTo(task.ownerAgent(), MAX_OWNER),
                    task.priority(),
                    task.status().wireName(),
                    toJson(task.dependsOn()),
                    toJson(task.outputs()),
                    toJson(task.acceptance()),
                    trimTo(task.note(), MAX_NOTE),
                    task.attempt(),
                    trimTo(task.error(), MAX_NOTE),
                    task.startedAt(),
                    task.finishedAt(),
                    now,
                    now);
        }
        return list(plan);
    }

    public List<DevTask> list(String planId) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        List<TaskRow> rows = mapper.listByPlan(plan);
        List<DevTask> tasks = new ArrayList<>(rows.size());
        for (TaskRow row : rows) {
            tasks.add(map(row));
        }
        return List.copyOf(tasks);
    }

    public Optional<DevTask> find(String planId, String taskId) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        String task = requireId(taskId, "任务 id", MAX_TASK_ID);
        return Optional.ofNullable(mapper.find(plan, task)).map(DevTaskStore::map);
    }

    /** 更新状态；返回 false 表示任务不存在或未变化。 */
    public boolean updateStatus(
            String planId, String taskId, DevTaskStatus status, String note) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        String task = requireId(taskId, "任务 id", MAX_TASK_ID);
        if (status == null) {
            throw new PayrollException("任务状态不能为空");
        }
        return mapper.updateStatus(
                        plan, task, status.wireName(), trimTo(note, MAX_NOTE), LocalDateTime.now())
                > 0;
    }

    /** 手动改派负责人；空串表示清空。 */
    public boolean assign(String planId, String taskId, String ownerAgent) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        String task = requireId(taskId, "任务 id", MAX_TASK_ID);
        String owner = trimTo(ownerAgent, MAX_OWNER);
        return mapper.assign(plan, task, owner, LocalDateTime.now()) > 0;
    }

    /** 进入执行：状态置 RUNNING 并记录开始时间；调用方负责先校验状态流转。 */
    public boolean start(String planId, String taskId, String note) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        String task = requireId(taskId, "任务 id", MAX_TASK_ID);
        LocalDateTime now = LocalDateTime.now();
        return mapper.start(
                        plan, task, DevTaskStatus.RUNNING.wireName(), trimTo(note, MAX_NOTE), now, now)
                > 0;
    }

    /** 结束执行：写入终态、备注与失败原因，并记录结束时间。 */
    public boolean finish(
            String planId, String taskId, DevTaskStatus status, String note, String error) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        String task = requireId(taskId, "任务 id", MAX_TASK_ID);
        if (status == null) {
            throw new PayrollException("任务状态不能为空");
        }
        LocalDateTime now = LocalDateTime.now();
        return mapper.finish(
                        plan,
                        task,
                        status.wireName(),
                        trimTo(note, MAX_NOTE),
                        trimTo(error, MAX_NOTE),
                        now,
                        now)
                > 0;
    }

    /** 人工重试：次数加一并重置为 READY，清空上次开始/结束时间与失败原因。 */
    public boolean retry(String planId, String taskId, String note) {
        String plan = requireId(planId, "计划 id", MAX_PLAN_ID);
        String task = requireId(taskId, "任务 id", MAX_TASK_ID);
        return mapper.retry(
                        plan,
                        task,
                        DevTaskStatus.READY.wireName(),
                        trimTo(note, MAX_NOTE),
                        LocalDateTime.now())
                > 0;
    }

    /**
     * 启动恢复：上一实例遗留的 RUNNING 行已无执行线程，统一置为 FAILED 等待人工重试。
     *
     * @return 受影响行数
     */
    public int recoverInterrupted(String note, String error) {
        LocalDateTime now = LocalDateTime.now();
        return mapper.recoverInterrupted(
                DevTaskStatus.FAILED.wireName(),
                trimTo(note, MAX_NOTE),
                trimTo(error, MAX_NOTE),
                now,
                now,
                DevTaskStatus.RUNNING.wireName());
    }

    private static DevTask map(TaskRow row) {
        return new DevTask(
                row.rowId(),
                row.planId(),
                row.taskId(),
                row.title(),
                row.role(),
                row.ownerAgent(),
                row.priority(),
                DevTaskStatus.parse(row.status()).orElse(DevTaskStatus.PENDING),
                fromJson(row.dependsOnJson()),
                fromJson(row.outputsJson()),
                fromJson(row.acceptanceJson()),
                row.note(),
                row.attempt(),
                row.error(),
                row.startedAt(),
                row.finishedAt(),
                row.createdAt(),
                row.updatedAt());
    }

    private static void requireTask(DevTask task) {
        if (task == null) {
            throw new PayrollException("任务不能为空");
        }
        requireId(task.taskId(), "任务 id", MAX_TASK_ID);
        if (task.title().isBlank()) {
            throw new PayrollException("任务标题不能为空：" + task.taskId());
        }
        if (task.role().isBlank()) {
            throw new PayrollException("任务角色不能为空：" + task.taskId());
        }
    }

    private static String requireId(String value, String label, int maxLength) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || trimmed.length() > maxLength || !ID.matcher(trimmed).matches()) {
            throw new PayrollException(label + " 非法：" + value);
        }
        return trimmed;
    }

    private static String toJson(List<String> values) {
        List<String> normalized = new ArrayList<>();
        if (values != null) {
            for (String value : values) {
                if (value == null || value.isBlank()) {
                    continue;
                }
                if (normalized.size() >= MAX_ITEMS) {
                    break;
                }
                normalized.add(trimTo(value, MAX_ITEM_LENGTH));
            }
        }
        try {
            return JSON.writeValueAsString(normalized);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化任务字段失败：" + e.getMessage(), e);
        }
    }

    private static List<String> fromJson(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(value, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private static String trimTo(String value, int maxLength) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }
}
