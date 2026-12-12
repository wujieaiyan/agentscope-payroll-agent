package io.agentscope.examples.payroll.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.domain.OpsMetricsMalformedException;
import io.agentscope.examples.payroll.domain.OpsMetricsUnavailableException;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpsPrometheusClientTest {

    private FakePrometheusServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    @DisplayName("query_range 参数全部编码，查询字符串与步长按 Prometheus 契约传递")
    void queryRangeEncodesParameters() {
        server = FakePrometheusServer.start();
        OpsPrometheusClient client = client(server.baseUrl(), null, 1000);

        JsonNode data =
                client.queryRange(
                        "sum(rate(payroll_turn_duration_seconds_count{outcome=\"success\"}[5m]))",
                        Instant.ofEpochSecond(1_700_000_000L),
                        Instant.ofEpochSecond(1_700_000_600L),
                        60);

        assertNotNull(data.get("result"));
        FakePrometheusServer.Recorded recorded = server.requests().get(0);
        assertEquals("/api/v1/query_range", recorded.path());
        assertEquals(
                "sum(rate(payroll_turn_duration_seconds_count{outcome=\"success\"}[5m]))",
                recorded.params().get("query"));
        assertEquals("1700000000", recorded.params().get("start"));
        assertEquals("1700000600", recorded.params().get("end"));
        assertEquals("60", recorded.params().get("step"));
    }

    @Test
    @DisplayName("带令牌时发送 Bearer 头，label values 走标准路径")
    void labelValuesAndAuthorizationHeader() {
        server = FakePrometheusServer.start();
        OpsPrometheusClient client = client(server.baseUrl(), "dummy-token", 1000);

        JsonNode data = client.labelValues("instance");

        assertTrue(data.isArray());
        FakePrometheusServer.Recorded recorded = server.requests().get(0);
        assertEquals("/api/v1/label/instance/values", recorded.path());
        assertEquals("Bearer dummy-token", recorded.authorization());
    }

    @Test
    @DisplayName("非 2xx、坏 JSON、非 success 状态与超大响应体统一按上游异常处理")
    void malformedResponsesMapToMalformedException() {
        server = FakePrometheusServer.start();
        OpsPrometheusClient client = client(server.baseUrl(), null, 1000);

        server.setResponder((path, params) -> new FakePrometheusServer.Reply(500, "{}", 0));
        assertThrows(OpsMetricsMalformedException.class, () -> client.query("up"));

        server.setResponder((path, params) -> FakePrometheusServer.Reply.json("not-json"));
        assertThrows(OpsMetricsMalformedException.class, () -> client.query("up"));

        server.setResponder(
                (path, params) ->
                        FakePrometheusServer.Reply.json(
                                "{\"status\":\"error\",\"errorType\":\"bad_data\"}"));
        assertThrows(OpsMetricsMalformedException.class, () -> client.query("up"));

        StringBuilder oversized =
                new StringBuilder("{\"status\":\"success\",\"data\":{\"result\":[]},\"pad\":\"");
        oversized.append("x".repeat(1024 * 1024 + 64)).append("\"}");
        server.setResponder(
                (path, params) -> FakePrometheusServer.Reply.json(oversized.toString()));
        assertThrows(OpsMetricsMalformedException.class, () -> client.query("up"));
    }

    @Test
    @DisplayName("超时与连接失败按数据源不可用处理")
    void transportFailuresMapToUnavailableException() {
        server =
                FakePrometheusServer.start(
                        (path, params) -> new FakePrometheusServer.Reply(200, "{}", 800));
        OpsPrometheusClient slow = client(server.baseUrl(), null, 200);
        assertThrows(OpsMetricsUnavailableException.class, () -> slow.query("up"));

        String baseUrl = server.baseUrl();
        server.close();
        server = null;
        OpsPrometheusClient offline = client(baseUrl, null, 1000);
        assertThrows(OpsMetricsUnavailableException.class, () -> offline.query("up"));
    }

    private static OpsPrometheusClient client(String baseUrl, String token, long requestTimeoutMs) {
        OpsMetricsProperties properties =
                new OpsMetricsProperties(true, baseUrl, 500, requestTimeoutMs, 1000, token);
        return new OpsPrometheusClient(properties, new ObjectMapper());
    }

    @Test
    @DisplayName("实例列表响应解析为 metric 标签与值")
    void queryReturnsDataNode() {
        server = FakePrometheusServer.start();
        OpsPrometheusClient client = client(server.baseUrl(), null, 1000);

        JsonNode data = client.query("time() - max by (instance, job) (timestamp(up))");

        assertEquals("vector", data.get("resultType").asText());
        assertEquals(
                "payroll-1", data.get("result").get(0).get("metric").get("instance").asText());
        Map<String, String> params = server.requests().get(0).params();
        assertEquals("time() - max by (instance, job) (timestamp(up))", params.get("query"));
    }
}
