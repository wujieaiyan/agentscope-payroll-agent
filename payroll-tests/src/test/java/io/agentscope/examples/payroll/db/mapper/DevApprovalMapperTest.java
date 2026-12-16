package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.DevApprovalMapper.BatchRow;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** DevApprovalMapper 的边界：空结果、pending 过滤、decided_at 可空与一次性决策。 */
@Tag("integration")
class DevApprovalMapperTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 13, 9, 30);

    private PayrollDatabase database;
    private DevApprovalMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("dev-approval-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(DevApprovalMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    private void create(String batchId, String planId, String status, String itemsJson, LocalDateTime at) {
        assertEquals(1, mapper.create(batchId, planId, "汇总 " + batchId, status, itemsJson, at));
    }

    @Test
    @DisplayName("无记录时 find 返回 null，listByPlan / listPendingByPlan 返回空集合")
    void emptyResults() {
        assertNull(mapper.find("missing"));
        assertTrue(mapper.listByPlan("plan-empty").isEmpty());
        assertTrue(mapper.listPendingByPlan("plan-empty").isEmpty());
    }

    @Test
    @DisplayName("创建后决策列取默认值、decided_at 为空，pending 过滤只返回待决策批次")
    void createDefaultsAndPendingFilter() {
        create("b-pending", "plan-a", "pending", "[]", BASE);
        create("b-approved", "plan-a", "approved", "[]", BASE.plusMinutes(1));
        create("b-other", "plan-b", "pending", "[]", BASE.plusMinutes(2));

        BatchRow pending = mapper.find("b-pending");
        assertNotNull(pending);
        assertEquals("汇总 b-pending", pending.summary());
        assertEquals("", pending.decidedBy());
        assertEquals("", pending.note());
        assertNull(pending.decidedAt());

        List<BatchRow> all = mapper.listByPlan("plan-a");
        assertEquals(List.of("b-approved", "b-pending"), all.stream().map(BatchRow::batchId).toList());
        List<BatchRow> pendingOnly = mapper.listPendingByPlan("plan-a");
        assertEquals(List.of("b-pending"), pendingOnly.stream().map(BatchRow::batchId).toList());
    }

    @Test
    @DisplayName("decide 只对 pending 生效一次，并整体改写 items_json")
    void decideIsOneShot() {
        create("b-1", "plan-c", "pending", "[]", BASE);

        assertEquals(
                1,
                mapper.decide("b-1", "approved", "[{\"task\":\"n1\"}]", "alice", "全部通过", BASE.plusMinutes(3)));
        BatchRow decided = mapper.find("b-1");
        assertEquals("approved", decided.status());
        assertEquals("[{\"task\":\"n1\"}]", decided.itemsJson());
        assertEquals("alice", decided.decidedBy());
        assertEquals("全部通过", decided.note());
        assertEquals(BASE.plusMinutes(3), decided.decidedAt());

        assertEquals(
                0,
                mapper.decide("b-1", "rejected", "[]", "bob", "重复决策", BASE.plusMinutes(4)));
        assertEquals("approved", mapper.find("b-1").status());
        assertEquals("[{\"task\":\"n1\"}]", mapper.find("b-1").itemsJson());
    }
}
