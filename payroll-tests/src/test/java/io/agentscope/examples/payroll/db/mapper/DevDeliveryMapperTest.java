package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.DevDeliveryMapper.DeliveryRow;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** DevDeliveryMapper 的边界：空结果、创建默认值、decided_at 可空与一次性决策。 */
@Tag("integration")
class DevDeliveryMapperTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 13, 9, 30);

    private PayrollDatabase database;
    private DevDeliveryMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("dev-delivery-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(DevDeliveryMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    private void create(String deliveryId, String planId, LocalDateTime at) {
        assertEquals(
                1,
                mapper.create(
                        deliveryId,
                        planId,
                        "dev-team/demo",
                        "",
                        "PR " + deliveryId,
                        "body",
                        "pending",
                        "[]",
                        at));
    }

    @Test
    @DisplayName("无记录时 find 返回 null，listByPlan 返回空集合")
    void emptyResults() {
        assertNull(mapper.find("missing"));
        assertTrue(mapper.listByPlan("plan-empty").isEmpty());
    }

    @Test
    @DisplayName("创建后状态为 pending、决策列取默认值，decided_at 为空")
    void createAppliesDefaults() {
        create("d-1", "plan-a", BASE);

        DeliveryRow row = mapper.find("d-1");
        assertNotNull(row);
        assertEquals("plan-a", row.planId());
        assertEquals("dev-team/demo", row.branch());
        assertEquals("", row.baseCommit());
        assertEquals("PR d-1", row.prTitle());
        assertEquals("body", row.prBody());
        assertEquals("pending", row.status());
        assertEquals("[]", row.patchesJson());
        assertEquals("", row.commitId());
        assertEquals("", row.decidedBy());
        assertEquals("", row.note());
        assertEquals(BASE, row.createdAt());
        assertNull(row.decidedAt());
    }

    @Test
    @DisplayName("decide 只对 pending 生效一次，写入 commit 与决策人")
    void decideIsOneShot() {
        create("d-2", "plan-a", BASE);

        assertEquals(
                1,
                mapper.decide("d-2", "approved", "0123456789abcdef", "alice", "已建分支", BASE.plusMinutes(3)));
        DeliveryRow decided = mapper.find("d-2");
        assertEquals("approved", decided.status());
        assertEquals("0123456789abcdef", decided.commitId());
        assertEquals("alice", decided.decidedBy());
        assertEquals("已建分支", decided.note());
        assertEquals(BASE.plusMinutes(3), decided.decidedAt());

        assertEquals(
                0,
                mapper.decide("d-2", "rejected", "fedcba9876543210", "bob", "重复决策", BASE.plusMinutes(4)));
        assertEquals("approved", mapper.find("d-2").status());
    }

    @Test
    @DisplayName("listByPlan 按 created_at 倒序返回本计划的申请")
    void listOrdersByCreatedAtDesc() {
        create("d-old", "plan-b", BASE);
        create("d-new", "plan-b", BASE.plusMinutes(5));
        create("d-other", "plan-c", BASE.plusMinutes(9));

        List<DeliveryRow> rows = mapper.listByPlan("plan-b");
        assertEquals(List.of("d-new", "d-old"), rows.stream().map(DeliveryRow::deliveryId).toList());
    }
}
