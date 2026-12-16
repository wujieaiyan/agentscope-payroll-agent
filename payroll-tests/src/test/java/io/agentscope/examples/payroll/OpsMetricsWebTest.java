package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.ops.FakePrometheusServer;
import io.agentscope.examples.payroll.support.Permissions;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.AfterAll;

@SpringBootTest(
        classes = PayrollWebApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
class OpsMetricsWebTest {

    private static final Path OUTPUT_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("ops-metrics-web");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);
    private static final String ADMIN_PASSWORD = "Ops@Test123";
    private static final FakePrometheusServer PROMETHEUS = FakePrometheusServer.start();

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.output-dir", () -> OUTPUT_DIR.toString());
        registry.add("payroll.auth.enabled", () -> "true");
        registry.add("payroll.auth.force-password-change", () -> "false");
        registry.add("payroll.auth.admin-password", () -> ADMIN_PASSWORD);
        registry.add("payroll.ops.metrics.enabled", () -> "true");
        registry.add("payroll.ops.metrics.prometheus-url", PROMETHEUS::baseUrl);
        registry.add("payroll.ops.metrics.connect-timeout-ms", () -> "500");
        registry.add("payroll.ops.metrics.request-timeout-ms", () -> "400");
        registry.add("payroll.ops.metrics.max-points", () -> "1000");
    }

    @LocalServerPort
    private int port;

    @BeforeEach
    void resetPrometheus() {
        PROMETHEUS.setResponder(FakePrometheusServer.success());
    }

    @Test
    @DisplayName("运行监控：匿名 401、查看者 403、管理员 200，且登录态返回 ops_enabled")
    void opsEndpointsRequireOpsRead() throws Exception {
        HttpClient anonymous = newClient();
        assertEquals(401, getRaw(anonymous, "/api/ops/metrics/catalog").statusCode());

        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        assertTrue(get(admin, "/api/auth/me").contains("\"ops_enabled\":true"));

        String catalog = get(admin, "/api/ops/metrics/catalog");
        assertTrue(catalog.contains("\"enabled\":true"), catalog);
        assertTrue(catalog.contains("\"source\":\"prometheus\""), catalog);
        assertTrue(catalog.contains("\"refresh_seconds\":[30,60,300,0]"), catalog);
        assertTrue(catalog.contains("\"modes\":[\"single\",\"cluster\"]"), catalog);
        assertTrue(catalog.contains("总览"), catalog);
        assertTrue(catalog.contains("\"payroll-1\""), catalog);
        assertTrue(catalog.contains("\"ov.readyz\""), catalog);
        assertTrue(catalog.contains("\"chat.first.token\""), catalog);
        assertTrue(catalog.contains("\"available\":false"), catalog);
        assertFalse(catalog.contains("lastScrapeSecondsAgo"), catalog);

        createViewer(admin, "viewer_ops", "viewer-ops-pass");
        HttpClient viewer = newClient();
        login(viewer, "viewer_ops", "viewer-ops-pass");
        assertEquals(403, getRaw(viewer, "/api/ops/metrics/catalog").statusCode());
        assertEquals(
                403,
                getRaw(viewer, "/api/ops/metrics/panels?group=overview").statusCode());
        assertFalse(
                Permissions.builtinRolePermissions()
                        .get(Permissions.ROLE_VIEWER)
                        .contains(Permissions.OPS_READ));
        assertFalse(
                Permissions.builtinRolePermissions()
                        .get(Permissions.ROLE_HR)
                        .contains(Permissions.OPS_READ));
    }

    @Test
    @DisplayName("面板接口按时间范围整形序列，snake_case 契约与步长正确")
    void panelsReturnShapedSeries() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        HttpResponse<String> response =
                getRaw(admin, "/api/ops/metrics/panels?group=overview&range=1h");
        assertEquals(200, response.statusCode(), response.body());
        String body = response.body();
        assertTrue(body.contains("\"range\":\"1h\""), body);
        assertTrue(body.contains("\"step\":60"), body);
        assertTrue(body.contains("\"status\":\"OK\""), body);
        assertTrue(body.contains("\"generated_at\""), body);
        assertTrue(body.contains("\"series\""), body);
        assertTrue(body.contains("\"value\":3.0") || body.contains("\"value\":3"), body);
        assertFalse(body.contains("generatedAt"), body);

        boolean sawTurnQuery =
                PROMETHEUS.requests().stream()
                        .map(recorded -> recorded.params().get("query"))
                        .filter(query -> query != null)
                        .anyMatch(query -> query.contains("payroll_turn_duration_seconds_bucket"));
        assertTrue(sawTurnQuery, "应向上游发起轮次耗时查询");
    }

    @Test
    @DisplayName("非法分组 404、非法范围/模式/实例 400，实例必须在目录内")
    void panelsValidateArguments() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        assertEquals(
                404,
                getRaw(admin, "/api/ops/metrics/panels?group=nope").statusCode());
        assertEquals(
                400,
                getRaw(admin, "/api/ops/metrics/panels?group=overview&range=2h").statusCode());
        assertEquals(
                400,
                getRaw(admin, "/api/ops/metrics/panels?group=overview&mode=weird").statusCode());
        assertEquals(
                400,
                getRaw(
                                admin,
                                "/api/ops/metrics/panels?group=overview&instance="
                                        + URLEncoder.encode(
                                                "bad\"id", StandardCharsets.UTF_8))
                        .statusCode());
        assertEquals(
                400,
                getRaw(admin, "/api/ops/metrics/panels?group=overview&instance=unknown-1")
                        .statusCode());
    }

    @Test
    @DisplayName("上游 5xx/坏 JSON 映射 502，超时映射 503，且失败不缓存")
    void panelsMapUpstreamFailures() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        try {
            PROMETHEUS.setResponder(
                    (path, params) -> new FakePrometheusServer.Reply(500, "{}", 0));
            HttpResponse<String> serverError =
                    getRaw(admin, "/api/ops/metrics/panels?group=sse");
            assertEquals(502, serverError.statusCode(), serverError.body());
            assertTrue(serverError.body().contains("监控数据源返回异常"), serverError.body());

            PROMETHEUS.setResponder(
                    (path, params) -> FakePrometheusServer.Reply.json("not-json"));
            assertEquals(
                    502,
                    getRaw(admin, "/api/ops/metrics/panels?group=model").statusCode());

            PROMETHEUS.setResponder(
                    (path, params) -> new FakePrometheusServer.Reply(200, "{}", 1200));
            HttpResponse<String> timeout =
                    getRaw(admin, "/api/ops/metrics/panels?group=queue");
            assertEquals(503, timeout.statusCode(), timeout.body());
            assertTrue(timeout.body().contains("监控数据源暂不可用"), timeout.body());
        } finally {
            PROMETHEUS.setResponder(FakePrometheusServer.success());
        }

        HttpResponse<String> recovered =
                getRaw(admin, "/api/ops/metrics/panels?group=queue");
        assertEquals(200, recovered.statusCode(), recovered.body());
        assertTrue(recovered.body().contains("\"status\":\"OK\""), recovered.body());
    }

    @Test
    @DisplayName("实例列表读取失败时目录仍返回 200，仅实例为空")
    void catalogDegradesWhenInstancesUnavailable() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        try {
            PROMETHEUS.setResponder(
                    (path, params) -> new FakePrometheusServer.Reply(500, "{}", 0));
            HttpResponse<String> response = getRaw(admin, "/api/ops/metrics/catalog");
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("\"instances\":[]"), response.body());
        } finally {
            PROMETHEUS.setResponder(FakePrometheusServer.success());
        }
    }

    private void createViewer(HttpClient admin, String username, String password)
            throws Exception {
        String body =
                """
                {"username":"%s","display_name":"监控访客","password":"%s","role_code":"VIEWER"}
                """
                        .formatted(username, password);
        HttpResponse<String> created = post(admin, "/api/admin/users", body);
        assertEquals(200, created.statusCode(), created.body());
        assertTrue(created.body().contains("\"role_code\":\"VIEWER\""), created.body());
    }

    private void login(HttpClient client, String username, String password) throws Exception {
        HttpResponse<String> response =
                post(
                        client,
                        "/api/auth/login",
                        "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
        assertEquals(200, response.statusCode(), response.body());
    }

    private HttpClient newClient() {
        CookieManager cookies = new CookieManager();
        cookies.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    private String get(HttpClient client, String path) throws Exception {
        HttpResponse<String> response = getRaw(client, path);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpResponse<String> getRaw(HttpClient client, String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(HttpClient client, String path, String body)
            throws Exception {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("payroll-ops-");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建测试输出目录", e);
        }
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
