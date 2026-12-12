package io.agentscope.examples.payroll.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.OpsMetricsMalformedException;
import io.agentscope.examples.payroll.domain.OpsMetricsUnavailableException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import io.agentscope.examples.payroll.ops.OpsMetricsService.InstanceInfo;
import io.agentscope.examples.payroll.ops.OpsMetricsService.PanelResult;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpsMetricsServiceTest {

    private FakePrometheusServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    @DisplayName("未启用时所有接口按数据源不可用拒绝，且不发起外部请求")
    void disabledServiceRejectsEveryCall() {
        OpsMetricsProperties properties =
                new OpsMetricsProperties(false, "", 500, 1000, 1000, null);
        OpsMetricsService service = service(properties);

        assertThrows(OpsMetricsUnavailableException.class, service::catalog);
        assertThrows(
                OpsMetricsUnavailableException.class,
                () -> service.panels("overview", "1h", null, null));
    }

    @Test
    @DisplayName("目录返回固定枚举、分组与已排序实例，刷新周期与时间范围匹配")
    void catalogShapesRuntimeMetadata() {
        server = FakePrometheusServer.start();
        OpsMetricsService service = service(properties(server.baseUrl()));

        var catalog = service.catalog();

        assertTrue(catalog.enabled());
        assertEquals("prometheus", catalog.source());
        assertEquals(List.of("15m", "1h", "6h", "24h", "7d"), catalog.ranges());
        assertEquals(List.of(30, 60, 300, 0), catalog.refreshSeconds());
        assertEquals(List.of("single", "cluster"), catalog.modes());
        assertEquals(7, catalog.groups().size());
        assertFalse(catalog.panels().isEmpty());
        assertEquals(
                List.of("payroll-1", "payroll-2"),
                catalog.instances().stream().map(InstanceInfo::instance).toList());
        assertEquals("payroll", catalog.instances().get(0).job());
        assertEquals(3L, catalog.instances().get(0).lastScrapeSecondsAgo());
    }

    @Test
    @DisplayName("分组、时间范围、部署模式与实例名全部在服务端校验")
    void rejectsInvalidArgumentsBeforeQueryingPanels() {
        server = FakePrometheusServer.start();
        OpsMetricsService service = service(properties(server.baseUrl()));

        assertThrows(
                PayrollNotFoundException.class,
                () -> service.panels("nope", "1h", null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.panels("overview", "2h", null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.panels("overview", "1h", null, "weird"));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.panels("overview", "1h", "bad\"instance", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.panels("overview", "1h", "unknown-1", null));
    }

    @Test
    @DisplayName("部署模式与实例作为标签选择器绑定进 PromQL，不留未替换占位符")
    void bindsFiltersIntoTemplates() {
        server = FakePrometheusServer.start();
        OpsMetricsService service = service(properties(server.baseUrl()));

        service.panels("chat", "1h", "payroll-1", "single");

        List<String> queries =
                server.requests().stream()
                        .map(recorded -> recorded.params().get("query"))
                        .filter(query -> query != null)
                        .toList();
        assertTrue(
                queries.stream()
                        .anyMatch(
                                query ->
                                        query.contains("deployment_mode=\"single\"")
                                                && query.contains("instance=\"payroll-1\"")),
                queries.toString());
        assertTrue(queries.stream().noneMatch(query -> query.contains("$")), queries.toString());
    }

    @Test
    @DisplayName("同一参数组合命中 5 秒缓存，换时间范围会重新查询上游")
    void cachesSuccessfulResponseForFiveSeconds() {
        server = FakePrometheusServer.start();
        OpsMetricsService service = service(properties(server.baseUrl()));

        service.panels("overview", "1h", null, null);
        int afterFirst = server.requestCount();
        service.panels("overview", "1h", null, null);
        assertEquals(afterFirst, server.requestCount());

        service.panels("overview", "6h", null, null);
        assertTrue(server.requestCount() > afterFirst);
    }

    @Test
    @DisplayName("点数超过上限时截取尾部并标记 TRUNCATED")
    void truncatesOversizedSeries() {
        server =
                FakePrometheusServer.start(
                        respondWithMatrix(60, FakePrometheusServer.vector()));
        OpsMetricsService service =
                service(new OpsMetricsProperties(true, server.baseUrl(), 500, 1000, 50, null));

        var response = service.panels("overview", "15m", null, null);

        PanelResult seriesPanel =
                response.panels().stream()
                        .filter(panel -> panel.id().equals("ov.turn.p95.series"))
                        .findFirst()
                        .orElseThrow();
        assertEquals("TRUNCATED", seriesPanel.status());
        assertEquals(50, seriesPanel.series().get(0).points().size());
        assertEquals(
                1_700_000_000L + 59 * 60L,
                seriesPanel.series().get(0).points().get(49).ts() / 1000L);
    }

    @Test
    @DisplayName("空结果统一为 NO_DATA，不把缺失数据当成 0")
    void emptyResultIsNoData() {
        server =
                FakePrometheusServer.start(
                        (path, params) ->
                                FakePrometheusServer.Reply.json(
                                        "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":[]}}"));
        OpsMetricsService service = service(properties(server.baseUrl()));

        var response = service.panels("overview", "1h", null, null);

        assertFalse(response.panels().isEmpty());
        for (PanelResult panel : response.panels()) {
            assertEquals("NO_DATA", panel.status(), panel.id());
            assertNull(panel.value(), panel.id());
            assertTrue(panel.series().isEmpty(), panel.id());
        }
    }

    @Test
    @DisplayName("NaN 点被丢弃，面板读数取最后一个有限值")
    void dropsNonFiniteValues() {
        String nonFinite =
                """
                {"status":"success","data":{"resultType":"matrix","result":[
                  {"metric":{"instance":"payroll-1"},
                   "values":[[1700000000,"NaN"],[1700000060,"2.5"]]}
                ]}}
                """;
        server =
                FakePrometheusServer.start(
                        (path, params) ->
                                path.equals("/api/v1/query")
                                        ? FakePrometheusServer.Reply.json(
                                                "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[]}}")
                                        : FakePrometheusServer.Reply.json(nonFinite));
        OpsMetricsService service = service(properties(server.baseUrl()));

        var response = service.panels("overview", "15m", null, null);

        PanelResult seriesPanel =
                response.panels().stream()
                        .filter(panel -> panel.id().equals("ov.turn.p95.series"))
                        .findFirst()
                        .orElseThrow();
        assertEquals("OK", seriesPanel.status());
        assertEquals(1, seriesPanel.series().get(0).points().size());
        assertEquals(2.5, seriesPanel.series().get(0).points().get(0).value());
        assertEquals(2.5, seriesPanel.value());
    }

    @Test
    @DisplayName("失败响应不进入缓存，上游恢复后同一参数可立即取到新数据")
    void doesNotCacheFailures() {
        server = FakePrometheusServer.start();
        OpsMetricsService service = service(properties(server.baseUrl()));

        server.setResponder((path, params) -> new FakePrometheusServer.Reply(500, "{}", 0));
        assertThrows(
                OpsMetricsMalformedException.class,
                () -> service.panels("sse", "1h", null, null));

        server.setResponder(FakePrometheusServer.success());
        var response = service.panels("sse", "1h", null, null);
        assertFalse(response.panels().get(0).series().isEmpty());
    }

    @Test
    @DisplayName("实例列表查询失败时退回 label values；两者都失败时目录只降级实例为空")
    void instanceFallbackAndCatalogDegradation() {
        server =
                FakePrometheusServer.start(
                        (path, params) ->
                                path.startsWith("/api/v1/label/")
                                        ? FakePrometheusServer.Reply.json(
                                                "{\"status\":\"success\",\"data\":[\"payroll-9\"]}")
                                        : FakePrometheusServer.Reply.json(
                                                "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[]}}"));
        OpsMetricsService service = service(properties(server.baseUrl()));
        assertEquals(
                List.of("payroll-9"),
                service.catalog().instances().stream()
                        .map(InstanceInfo::instance)
                        .toList());

        server.setResponder((path, params) -> new FakePrometheusServer.Reply(500, "{}", 0));
        var degraded = service.catalog();
        assertNotNull(degraded);
        assertTrue(degraded.instances().isEmpty());
    }

    private static BiFunction<String, Map<String, String>, FakePrometheusServer.Reply>
            respondWithMatrix(int points, String vectorBody) {
        return (path, params) -> {
            if (path.startsWith("/api/v1/label/")) {
                return FakePrometheusServer.Reply.json(
                        "{\"status\":\"success\",\"data\":[\"payroll-1\",\"payroll-2\"]}");
            }
            return path.equals("/api/v1/query")
                    ? FakePrometheusServer.Reply.json(vectorBody)
                    : FakePrometheusServer.Reply.json(FakePrometheusServer.matrix(points));
        };
    }

    private static OpsMetricsProperties properties(String baseUrl) {
        return new OpsMetricsProperties(true, baseUrl, 500, 1000, 1000, null);
    }

    private static OpsMetricsService service(OpsMetricsProperties properties) {
        return new OpsMetricsService(
                properties,
                new OpsPrometheusClient(properties, new com.fasterxml.jackson.databind.ObjectMapper()),
                new OpsPanelCatalog());
    }
}
