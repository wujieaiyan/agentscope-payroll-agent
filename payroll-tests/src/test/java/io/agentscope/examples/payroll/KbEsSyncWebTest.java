package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.DesiredState;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.EsSyncRow;
import io.agentscope.examples.payroll.kb.KbEsSyncModels.FailureType;
import io.agentscope.examples.payroll.kb.KbEsSyncStore;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** ES 索引同步运维接口（规格 §5.5）：系列角色门禁、全局总览仅平台管理员、重试入队。 */
@SpringBootTest(
        classes = PayrollWebApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
class KbEsSyncWebTest {

    private static final String ADMIN_PASSWORD = "kb-es-sync-admin-pass";
    private static final Path OUTPUT_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("kb-es-sync-web");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.output-dir", () -> OUTPUT_DIR.toString());
        registry.add("payroll.auth.enabled", () -> "true");
        registry.add("payroll.auth.force-password-change", () -> "false");
        registry.add("payroll.auth.admin-password", () -> ADMIN_PASSWORD);
        registry.add("payroll.kb.storage-dir", () -> OUTPUT_DIR.resolve("kb").toString());
        registry.add("payroll.kb.es-enabled", () -> "true");
        registry.add("payroll.kb.es-url", () -> "http://127.0.0.1:1");
        registry.add("payroll.kb.es-sync.enabled", () -> "true");
        registry.add("payroll.kb.es-sync.poll-interval-seconds", () -> "3600");
        registry.add("payroll.kb.es-sync.reconcile-interval-minutes", () -> "0");
        registry.add("payroll.kb.embedding-base-url", () -> "http://127.0.0.1:1");
        registry.add("payroll.kb.embedding-dim", () -> "768");
        registry.add("payroll.kb.answer-enabled", () -> "false");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private KbEsSyncStore syncStore;

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }

    @Test
    @DisplayName("系列同步接口按角色门禁：READER 只读摘要，EDITOR 可重试，OWNER 可对账")
    void enforcesRoleGatesOnSeriesSyncEndpoints() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        long deptId = firstDepartmentId(admin);
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        createUser(admin, "sync_viewer_" + suffix, "sync-viewer-pass", "VIEWER");
        createUser(admin, "sync_editor_" + suffix, "sync-editor-pass", "VIEWER");
        createUser(admin, "sync_owner_" + suffix, "sync-owner-pass", "HR");
        HttpClient viewer = newClient();
        login(viewer, "sync_viewer_" + suffix, "sync-viewer-pass");
        HttpClient editor = newClient();
        login(editor, "sync_editor_" + suffix, "sync-editor-pass");
        HttpClient owner = newClient();
        login(owner, "sync_owner_" + suffix, "sync-owner-pass");

        String created =
                post(
                        owner,
                        "/api/kb/series",
                        """
                        {"name":"同步运维库-%s","deptId":%d,"description":"同步",
                         "indexStrategy":"HYBRID","draft":false}
                        """
                                .formatted(suffix, deptId));
        long seriesId = longField(created, "id");
        post(
                admin,
                "/api/kb/series/" + seriesId + "/members",
                """
                {"subjectType":"USER","subjectIds":[%d],"role":"READER"}
                """
                        .formatted(userId(admin, "sync_viewer_" + suffix)));
        post(
                admin,
                "/api/kb/series/" + seriesId + "/members",
                """
                {"subjectType":"USER","subjectIds":[%d],"role":"EDITOR"}
                """
                        .formatted(userId(admin, "sync_editor_" + suffix)));
        seedFailedRow(seriesId, 900_001L);

        String summary = get(viewer, "/api/kb/series/" + seriesId + "/es-sync/summary");
        assertTrue(summary.contains("\"role\":\"READER\""), summary);
        assertTrue(summary.contains("\"es_enabled\":true"), summary);
        assertTrue(summary.contains("\"es_sync_enabled\":true"), summary);
        assertTrue(summary.contains("\"failed\":1"), summary);
        assertTrue(summary.contains("\"PERMANENT\":1"), summary);

        assertEquals(
                403,
                postRaw(viewer, "/api/kb/series/" + seriesId + "/es-sync/reconcile", "")
                        .statusCode());
        assertEquals(
                403,
                postRaw(viewer, "/api/kb/series/" + seriesId + "/es-sync/retry", "")
                        .statusCode());

        assertEquals(
                403,
                postRaw(editor, "/api/kb/series/" + seriesId + "/es-sync/reconcile", "")
                        .statusCode());
        String retried =
                post(editor, "/api/kb/series/" + seriesId + "/es-sync/retry", "");
        assertTrue(retried.contains("\"requeued\":1"), retried);
        assertTrue(retried.contains("\"enabled\":true"), retried);
        String afterRetry = get(viewer, "/api/kb/series/" + seriesId + "/es-sync/summary");
        assertTrue(afterRetry.contains("\"failed\":0"), afterRetry);
        assertTrue(afterRetry.contains("\"PENDING\":1"), afterRetry);

        String reconciled =
                post(owner, "/api/kb/series/" + seriesId + "/es-sync/reconcile", "");
        assertTrue(reconciled.contains("\"enabled\":true"), reconciled);
        assertTrue(reconciled.contains("\"series_id\":" + seriesId), reconciled);

        assertEquals(
                403, getRaw(viewer, "/api/kb/es-sync/overview").statusCode());
        String overview = get(admin, "/api/kb/es-sync/overview");
        assertTrue(overview.contains("\"es_enabled\":true"), overview);
        assertTrue(overview.contains("\"retrieval_fallback\""), overview);
        assertTrue(overview.contains("\"ES_DISABLED\""), overview);
        assertTrue(overview.contains("\"ES_UNAVAILABLE\""), overview);
        assertTrue(overview.contains("\"ES_SYNC_PENDING\""), overview);
        assertTrue(overview.contains("\"top_failing_series\""), overview);
    }

    private void seedFailedRow(long seriesId, long documentId) {
        Instant now = Instant.now();
        EsSyncRow row =
                syncStore.markDirty(seriesId, documentId, DesiredState.UPSERT, now).orElseThrow();
        assertTrue(
                syncStore.claim(
                        row.syncId(), row.revision(), "web-tok", now, now.plusSeconds(60), true));
        assertTrue(
                syncStore.markFailed(
                        row.syncId(),
                        row.revision(),
                        "web-tok",
                        FailureType.PERMANENT,
                        1,
                        "ES_PERMANENT",
                        "bad mapping",
                        null,
                        now));
    }

    private long firstDepartmentId(HttpClient admin) throws Exception {
        String body = get(admin, "/api/admin/departments");
        Matcher matcher = Pattern.compile("\"id\":(\\d+)").matcher(body);
        assertTrue(matcher.find(), body);
        return Long.parseLong(matcher.group(1));
    }

    private long userId(HttpClient admin, String username) throws Exception {
        String body = get(admin, "/api/admin/users");
        Matcher matcher =
                Pattern.compile("\"id\":(\\d+),[^}]*\"username\":\"" + Pattern.quote(username) + "\"")
                        .matcher(body);
        if (!matcher.find()) {
            matcher = Pattern.compile("\"username\":\"" + Pattern.quote(username) + "\"")
                    .matcher(body);
            assertTrue(matcher.find(), body);
        }
        String window = body.substring(Math.max(0, matcher.start() - 200), matcher.end());
        Matcher idMatcher = Pattern.compile("\"id\":(\\d+)").matcher(window);
        assertTrue(idMatcher.find(), body);
        return Long.parseLong(idMatcher.group(1));
    }

    private void createUser(HttpClient admin, String username, String password, String role)
            throws Exception {
        String body =
                """
                {"username":"%s","display_name":"%s","password":"%s","role_code":"%s"}
                """
                        .formatted(username, username, password, role);
        String created = post(admin, "/api/admin/users", body);
        assertTrue(created.contains("\"username\":\"" + username + "\""), created);
    }

    private void login(HttpClient client, String username, String password) throws Exception {
        HttpResponse<String> response =
                postRaw(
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

    private HttpResponse<String> getRaw(HttpClient client, String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String get(HttpClient client, String path) throws Exception {
        HttpResponse<String> response = getRaw(client, path);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private String post(HttpClient client, String path, String body) throws Exception {
        HttpResponse<String> response = postRaw(client, path, body);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpResponse<String> postRaw(HttpClient client, String path, String body)
            throws Exception {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private long longField(String body, String field) {
        Matcher matcher = Pattern.compile("\"" + field + "\":(\\d+)").matcher(body);
        assertTrue(matcher.find(), body);
        return Long.parseLong(matcher.group(1));
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("payroll-kb-es-sync-web-");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建测试输出目录", e);
        }
    }
}
