package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.DevTaskMapper.TaskRow;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** DevTaskMapper 的边界：空结果、排序、可空运行列、状态机条件更新与唯一约束。 */
@Tag("integration")
class DevTaskMapperTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 13, 9, 30);

    private PayrollDatabase database;
    private DevTaskMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("dev-task-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(DevTaskMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    private void insert(String planId, String taskId, int priority, String status, String owner) {
        assertEquals(
                1,
                mapper.insert(
                        planId,
                        taskId,
                        "任务 " + taskId,
                        "project-backend",
                        owner,
                        priority,
                        status,
                        null,
                        null,
                        null,
                        "",
                        0,
                        "",
                        null,
                        null,
                        BASE,
                        BASE));
    }

    @Test
    @DisplayName("无记录时 find 返回 null，listByPlan 返回空集合，deleteByPlan 影响 0 行")
    void emptyResults() {
        assertNull(mapper.find("plan-empty", "n1"));
        assertTrue(mapper.listByPlan("plan-empty").isEmpty());
        assertEquals(0, mapper.deleteByPlan("plan-empty"));
    }

    @Test
    @DisplayName("插入后整行往返，started_at / finished_at 默认可空")
    void insertRoundTripsNullableRunColumns() {
        insert("plan-a", "n1", 1, "pending", "");

        TaskRow row = mapper.find("plan-a", "n1");
        assertNotNull(row);
        assertTrue(row.rowId() > 0);
        assertEquals("plan-a", row.planId());
        assertEquals("n1", row.taskId());
        assertEquals("project-backend", row.role());
        assertEquals(1, row.priority());
        assertEquals("pending", row.status());
        assertNull(row.dependsOnJson());
        assertNull(row.outputsJson());
        assertNull(row.acceptanceJson());
        assertEquals(0, row.attempt());
        assertEquals("", row.error());
        assertNull(row.startedAt());
        assertNull(row.finishedAt());
        assertEquals(BASE, row.createdAt());
        assertEquals(BASE, row.updatedAt());
    }

    @Test
    @DisplayName("listByPlan 按 priority 降序、同优先级按 row_id 升序")
    void listOrdersByPriorityThenRowId() {
        insert("plan-b", "low", 1, "pending", "");
        insert("plan-b", "high-1", 5, "pending", "");
        insert("plan-b", "high-2", 5, "pending", "");

        List<TaskRow> rows = mapper.listByPlan("plan-b");
        assertEquals(List.of("high-1", "high-2", "low"), rows.stream().map(TaskRow::taskId).toList());
    }

    @Test
    @DisplayName("start → finish → retry 维护 started_at / finished_at / error 与尝试次数")
    void runColumnsFollowStateMachine() {
        insert("plan-c", "n1", 2, "pending", "dev-a");

        assertEquals(1, mapper.start("plan-c", "n1", "running", "开始", BASE.plusMinutes(1), BASE.plusMinutes(1)));
        TaskRow started = mapper.find("plan-c", "n1");
        assertEquals("running", started.status());
        assertEquals(BASE.plusMinutes(1), started.startedAt());
        assertNull(started.finishedAt());
        assertEquals("", started.error());

        assertEquals(
                1,
                mapper.finish("plan-c", "n1", "failed", "失败", "编译错误", BASE.plusMinutes(5), BASE.plusMinutes(5)));
        TaskRow finished = mapper.find("plan-c", "n1");
        assertEquals("failed", finished.status());
        assertEquals("编译错误", finished.error());
        assertEquals(BASE.plusMinutes(5), finished.finishedAt());

        assertEquals(1, mapper.retry("plan-c", "n1", "pending", "重试", BASE.plusMinutes(6)));
        TaskRow retried = mapper.find("plan-c", "n1");
        assertEquals("pending", retried.status());
        assertEquals(1, retried.attempt());
        assertEquals("", retried.error());
        assertNull(retried.startedAt());
        assertNull(retried.finishedAt());
        assertEquals(BASE.plusMinutes(6), retried.updatedAt());
    }

    @Test
    @DisplayName("按计划+任务的条件更新只影响匹配行，未知任务返回 0")
    void conditionalUpdatesAreScoped() {
        insert("plan-d", "n1", 1, "running", "");
        insert("plan-d", "n2", 1, "failed", "");
        insert("plan-e", "n3", 1, "running", "");

        assertEquals(0, mapper.updateStatus("plan-d", "missing", "done", "", BASE));
        assertEquals(0, mapper.assign("plan-d", "missing", "dev-b", BASE));

        assertEquals(
                2,
                mapper.recoverInterrupted(
                        "interrupted", "进程中断", "服务重启", BASE.plusMinutes(7), BASE.plusMinutes(7), "running"));
        assertEquals("interrupted", mapper.find("plan-d", "n1").status());
        assertEquals("interrupted", mapper.find("plan-e", "n3").status());
        assertEquals("failed", mapper.find("plan-d", "n2").status());
    }

    @Test
    @DisplayName("同一计划内重复 task_id 抛 DuplicateKeyException")
    void duplicatePlanTaskIsRejected() {
        insert("plan-f", "n1", 1, "pending", "");

        assertThrows(
                DuplicateKeyException.class, () -> insert("plan-f", "n1", 9, "done", "dev-b"));
    }
}
