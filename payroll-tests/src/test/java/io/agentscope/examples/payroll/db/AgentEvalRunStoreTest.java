package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.agent.AgentEvalRunStore;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

@Tag("integration")
class AgentEvalRunStoreTest {

    private AgentEvalRunStore store;

    @BeforeEach
    void setUp() {
        store =
                PayrollMappers.forDatabase(MySqlTestDatabase.openDatabase("eval-run-" + System.nanoTime()))
                        .agentEvalRunStore();
    }

    @Test
    @DisplayName("写入后可按 run_id 取回全文，列表按时间倒序且不带 report_json")
    void recordsAndListsWithoutReport() {
        long first = store.record(run("payroll-calculator", "suite-a", "{\"metrics\":{}}"));
        long second = store.record(run("payroll-calculator", "suite-b", "{\"metrics\":{}}"));

        AgentEvalRunStore.Run detail = store.find(first).orElseThrow();
        assertEquals(first, detail.runId());
        assertEquals(7, detail.agentVersionNo());
        assertEquals("payroll-system=v2", detail.promptVersions());
        assertEquals("{\"metrics\":{}}", detail.reportJson());

        List<AgentEvalRunStore.Run> recent = store.recent("payroll-calculator", 10);
        assertEquals(2, recent.size());
        assertEquals(second, recent.get(0).runId());
        assertNull(recent.get(0).reportJson());
        assertTrue(store.recent("payroll-validator", 10).isEmpty());
    }

    @Test
    @DisplayName("latestBefore 只取同一智能体同一套件、且排除本次 run")
    void latestBeforeSkipsCurrentRunAndOtherSuites() {
        long older = store.record(run("payroll-calculator", "suite-a", "{\"metrics\":{}}"));
        long newer = store.record(run("payroll-calculator", "suite-a", "{\"metrics\":{}}"));
        store.record(run("payroll-calculator", "suite-b", "{\"metrics\":{}}"));

        assertEquals(
                older,
                store.latestBefore("payroll-calculator", "suite-a", newer).orElseThrow().runId());
        assertTrue(
                store.latestBefore("payroll-calculator", "suite-c", newer).isEmpty());
    }

    private static AgentEvalRunStore.NewRun run(String agentId, String suite, String report) {
        return new AgentEvalRunStore.NewRun(
                agentId, 7, "payroll-system=v2", suite, 50, 49, 1000, 2000, 3000, "PASSED", report, "eval");
    }
}
