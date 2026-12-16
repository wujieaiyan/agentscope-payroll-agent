package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.prompt.PromptOverrideStore;
import io.agentscope.examples.payroll.router.KbRoutePlanner;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;

/**
 * G5 效果闸门：默认跳过，{@code -Dpayroll.eval.agent=true} 执行，且必须显式加 {@code -Dgroups=eval}。
 *
 * <p>只跑确定性层（L0 规则 + 规划器 + fixture 里的语义桩），不发任何模型请求；发布前人工跑一次，
 * 阈值不达标则不发版。结果写 {@code agent_eval_run}，管理台经
 * {@code GET /api/admin/agents/{id}/eval-runs} 只读查看。
 *
 * <p>默认写测试库；要对现网库留下记录时传
 * {@code -Dpayroll.eval.db-url=jdbc:mysql://... -Dpayroll.eval.db-user=... -Dpayroll.eval.db-password=...}。
 */
@Tag("eval")
@Tag("integration")
class AgentEvalTest {

    private static final String CASES = "/eval/agent-eval-cases.json";
    private static final String SUITE = "agent-routing-golden";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final KbRoutingPolicy.Options OPTIONS =
            new KbRoutingPolicy.Options(true, true, false, true, 20);

    @Test
    @DisplayName("50 题金标：precision ≥0.95、recall ≥0.90、负例误检 ≤2%，并落库")
    void goldenSuiteMeetsGate() throws IOException {
        Assumptions.assumeTrue(
                Boolean.getBoolean("payroll.eval.agent"),
                "默认跳过：设置 -Dpayroll.eval.agent=true 执行");
        JsonNode root;
        try (InputStream in = AgentEvalTest.class.getResourceAsStream(CASES)) {
            assertTrue(in != null, "缺少评测集 " + CASES);
            root = JSON.readTree(in);
        }
        JsonNode cases = root.path("cases");
        assertEquals(50, cases.size(), "评测集固定 50 条");

        long started = System.currentTimeMillis();
        int truePositive = 0;
        int falsePositive = 0;
        int falseNegative = 0;
        int passCount = 0;
        int payrollTotal = 0;
        int payrollHits = 0;
        List<String> failedIds = new ArrayList<>();
        for (JsonNode node : cases) {
            String id = node.path("id").asText();
            String question = node.path("question").asText();
            JsonNode fixture = node.path("fixture");
            boolean expected = node.path("expect").path("need_kb").asBoolean(false);
            boolean payroll = KbChatIntent.isPayroll(question);
            KbRoutingPolicy.Result l0 =
                    KbRoutingPolicy.decide(
                            question,
                            fixture.path("bound").asBoolean(false),
                            fixture.path("last_cited").asBoolean(false),
                            OPTIONS);
            boolean predicted =
                    KbRoutePlanner.plan(payroll, l0, semanticStub(fixture), null).need();

            if ("payroll".equals(node.path("category").asText())) {
                payrollTotal++;
                payrollHits += payroll ? 1 : 0;
            }
            if (predicted == expected) {
                passCount++;
                if (expected) {
                    truePositive++;
                }
            } else {
                failedIds.add(id);
                if (predicted) {
                    falsePositive++;
                } else {
                    falseNegative++;
                }
            }
        }
        int goldPositive = truePositive + falseNegative;
        int goldNegative = cases.size() - goldPositive;
        double precision = truePositive * 1D / Math.max(1, truePositive + falsePositive);
        double recall = truePositive * 1D / Math.max(1, goldPositive);
        double veto = falsePositive * 1D / Math.max(1, goldNegative);
        double payrollAccuracy = payrollHits * 1D / Math.max(1, payrollTotal);
        boolean passed =
                failedIds.isEmpty() && precision >= 0.95D && recall >= 0.90D && veto <= 0.02D;
        long durationMs = System.currentTimeMillis() - started;

        String agentId = System.getProperty("payroll.eval.agent-id", "payroll-calculator");
        int agentVersionNo = Integer.getInteger("payroll.eval.agent-version", 0);
        String actor = System.getProperty("payroll.eval.actor", "eval");
        PayrollDatabase database = database();
        try {
            PayrollMappers mappers = PayrollMappers.forDatabase(database);
            PromptOverrideStore prompts = mappers.promptOverrideStore();
            String promptVersions = prompts.definitions().stream()
                    .sorted(Comparator.comparing(PromptOverrideStore.Definition::key))
                    .map(definition -> definition.key() + "=v" + definition.currentVersionNo())
                    .collect(Collectors.joining(","));
            AgentEvalRunStore store = mappers.agentEvalRunStore();
            // -1 不匹配任何真实 run_id：取本次写入前的上一条同类运行当基线。
            AgentEvalRunStore.Run previous =
                    store.latestBefore(agentId, SUITE, -1L).orElse(null);
            String report =
                    report(
                            root,
                            agentVersionNo,
                            promptVersions,
                            cases.size(),
                            passCount,
                            precision,
                            recall,
                            veto,
                            payrollAccuracy,
                            failedIds,
                            previous);
            long runId =
                    store.record(
                            new AgentEvalRunStore.NewRun(
                                    agentId,
                                    agentVersionNo,
                                    promptVersions,
                                    SUITE,
                                    cases.size(),
                                    passCount,
                                    0,
                                    0,
                                    durationMs,
                                    passed ? "PASSED" : "FAILED",
                                    report,
                                    actor));
            System.out.printf(
                    "[agent-eval] run=%d %s，pass=%d/%d，precision=%.3f，recall=%.3f，"
                            + "veto=%.3f，payroll=%.3f，耗时=%dms%n",
                    runId,
                    passed ? "PASSED" : "FAILED",
                    passCount,
                    cases.size(),
                    precision,
                    recall,
                    veto,
                    payrollAccuracy,
                    durationMs);
        } finally {
            database.close();
        }

        assertEquals(List.of(), failedIds, "与期望不一致的用例：" + failedIds);
        assertTrue(precision >= 0.95D, "precision 未达标：" + precision);
        assertTrue(recall >= 0.90D, "recall 未达标：" + recall);
        assertTrue(veto <= 0.02D, "负例误检率过高：" + veto);
        assertTrue(payrollAccuracy >= 0.90D, "薪酬问题识别率未达标：" + payrollAccuracy);
    }

    private static String report(
            JsonNode root,
            int agentVersionNo,
            String promptVersions,
            int caseCount,
            int passCount,
            double precision,
            double recall,
            double veto,
            double payrollAccuracy,
            List<String> failedIds,
            AgentEvalRunStore.Run previous) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("suite", SUITE);
        report.put("cases_version", root.path("version").asText(""));
        report.put("agent_version_no", agentVersionNo);
        report.put("prompt_versions", promptVersions);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("case_count", caseCount);
        metrics.put("pass_count", passCount);
        metrics.put("precision", precision);
        metrics.put("recall", recall);
        metrics.put("veto", veto);
        metrics.put("payroll_accuracy", payrollAccuracy);
        report.put("metrics", metrics);
        report.put("failed_ids", failedIds);
        Map<String, Object> delta = new LinkedHashMap<>();
        if (previous == null || previous.reportJson() == null) {
            delta.put("previous_run_id", null);
        } else {
            delta.put("previous_run_id", previous.runId());
            try {
                JsonNode prior = JSON.readTree(previous.reportJson()).path("metrics");
                delta.put("precision", precision - prior.path("precision").asDouble());
                delta.put("recall", recall - prior.path("recall").asDouble());
                delta.put("veto", veto - prior.path("veto").asDouble());
                delta.put("payroll_accuracy", payrollAccuracy - prior.path("payroll_accuracy").asDouble());
            } catch (IOException e) {
                delta.put("previous_run_id", previous.runId());
                delta.put("unreadable", true);
            }
        }
        report.put("baseline_delta", delta);
        report.put("generated_at", LocalDateTime.now().toString());
        return JsonSupport.toJson(report);
    }

    private static PayrollDatabase database() {
        String url = System.getProperty("payroll.eval.db-url", "").trim();
        if (url.isEmpty()) {
            return MySqlTestDatabase.openDatabase("agent-eval-" + System.nanoTime());
        }
        return PayrollDatabase.open(
                url,
                System.getProperty("payroll.eval.db-user", "sa"),
                System.getProperty("payroll.eval.db-password", ""));
    }

    private static SemanticRouteClassifier.Decision semanticStub(JsonNode fixture) {
        String label = fixture.path("semantic_label").asText("");
        if (label.isBlank() || !fixture.path("semantic_confident").asBoolean(false)) {
            return null;
        }
        return new SemanticRouteClassifier.Decision(true, label, 0.9D, 0.3D, "eval-stub");
    }
}
