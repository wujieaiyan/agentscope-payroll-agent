package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.AfterAll;

/** G2 管理接口：权限、白名单、锚点、revision 冲突与版本时间线。 */
@SpringBootTest(
        classes = PayrollWebApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
class PromptAdminWebTest {

    private static final Path OUTPUT_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("prompt-admin-web");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);
    private static final String ADMIN_PASSWORD = "Prompt@Admin123";
    private static final String HR_PASSWORD = "Prompt@Hr123456";
    private static final String ANCHORED_BODY = "## 绝对规则\n\n金额必须来自工具，写库前请求确认。";

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.output-dir", () -> OUTPUT_DIR.toString());
        registry.add("payroll.auth.enabled", () -> "true");
        registry.add("payroll.auth.force-password-change", () -> "false");
        registry.add("payroll.auth.admin-password", () -> ADMIN_PASSWORD);
        registry.add("payroll.prompt.override.enabled", () -> "true");
        registry.add("payroll.prompt.override.rollout", () -> "all");
        registry.add("payroll.prompt.override.tunable-keys", () -> "common-rules");
        registry.add("payroll.prompt.override.instance-id", () -> "prompt-web-test");
    }

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("未登录 401，HR 无 prompt:manage 返回 403")
    void requiresPromptPermission() throws Exception {
        assertEquals(401, get("/api/prompts").statusCode());

        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        createHr(admin, "prompt-hr", HR_PASSWORD);

        HttpClient hr = newClient();
        login(hr, "prompt-hr", HR_PASSWORD);
        assertEquals(403, getRaw(hr, "/api/prompts").statusCode());
        assertEquals(
                403,
                putRaw(hr, "/api/prompts/common-rules", "{\"body\":\"" + ANCHORED_BODY + "\"}")
                        .statusCode());
    }

    @Test
    @DisplayName("列表暴露开关、白名单与逐键状态；详情给出基线与安全锚点")
    void listsCatalogWithBaselineAndAnchors() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        String list = bodyOf(get(admin, "/api/prompts"));
        assertTrue(list.contains("\"enabled\":true"), list);
        assertTrue(list.contains("\"rollout\":\"all\""), list);
        assertTrue(list.contains("\"instanceId\":\"prompt-web-test\""), list);
        assertTrue(list.contains("\"tunableKeys\":[\"common-rules\"]"), list);
        assertTrue(list.contains("\"key\":\"common-rules\""), list);
        assertTrue(list.contains("\"tunable\":false"), list);
        assertTrue(list.contains("\"overridden\":false"), list);

        String detail = bodyOf(get(admin, "/api/prompts/common-rules"));
        assertTrue(detail.contains("\"anchors\":[\"绝对规则\"]"), detail);
        assertTrue(detail.contains("禁止心算"), "基线正文应回显给编辑器");
        assertTrue(detail.contains("\"revision\":0"), detail);
        assertTrue(detail.contains("\"currentVersionNo\":0"), detail);
    }

    @Test
    @DisplayName("保存被白名单与安全锚点双重校验拦截")
    void saveRejectsNonTunableAndMissingAnchors() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        HttpResponse<String> missingAnchor =
                putRaw(
                        admin,
                        "/api/prompts/common-rules",
                        "{\"body\":\"# 改写\\n\\n没有安全段落\",\"changeNote\":\"试写\"}");
        assertEquals(400, missingAnchor.statusCode(), missingAnchor.body());
        assertTrue(missingAnchor.body().contains("安全锚点"), missingAnchor.body());

        HttpResponse<String> notTunable =
                putRaw(
                        admin,
                        "/api/prompts/general-rules",
                        "{\"body\":\"" + ANCHORED_BODY.replace("\n", "\\n") + "\"}");
        assertEquals(400, notTunable.statusCode(), notTunable.body());
        assertTrue(notTunable.body().contains("白名单"), notTunable.body());

        HttpResponse<String> unknown =
                putRaw(admin, "/api/prompts/no-such-prompt", "{\"body\":\"x\"}");
        assertEquals(400, unknown.statusCode(), unknown.body());
        assertTrue(unknown.body().contains("未知提示词"), unknown.body());

        String detail = bodyOf(get(admin, "/api/prompts/common-rules"));
        assertTrue(detail.contains("\"effective\":false"), detail);
        assertTrue(detail.contains("\"body\":\"\""), detail);
    }

    @Test
    @DisplayName("保存→版本→回滚→清除全链路：revision 过期返回 409，审计留痕")
    void versionLifecycle() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        String first =
                bodyOf(
                        putRaw(
                                admin,
                                "/api/prompts/common-rules",
                                "{\"body\":\"" + escaped(ANCHORED_BODY) + "\",\"changeNote\":\"首版\"}"));
        assertTrue(first.contains("\"currentVersionNo\":1"), first);
        assertTrue(first.contains("\"revision\":1"), first);

        String second =
                bodyOf(
                        putRaw(
                                admin,
                                "/api/prompts/common-rules?revision=1",
                                "{\"body\":\""
                                        + escaped(ANCHORED_BODY + "\n补充一句。")
                                        + "\",\"changeNote\":\"二版\"}"));
        assertTrue(second.contains("\"currentVersionNo\":2"), second);
        assertTrue(second.contains("\"revision\":2"), second);

        String versions = bodyOf(get(admin, "/api/prompts/common-rules/versions"));
        assertTrue(versions.contains("\"total\":2"), versions);
        assertTrue(versions.contains("\"current\":true"), versions);
        assertTrue(versions.contains("\"current\":false"), versions);

        HttpResponse<String> stale =
                putRaw(
                        admin,
                        "/api/prompts/common-rules?revision=1",
                        "{\"body\":\"" + escaped(ANCHORED_BODY) + "\"}");
        assertEquals(409, stale.statusCode(), stale.body());

        String rolled =
                bodyOf(
                        postRaw(
                                admin,
                                "/api/prompts/common-rules/rollback?versionNo=1&revision=2",
                                ""));
        assertTrue(rolled.contains("\"currentVersionNo\":1"), rolled);
        assertTrue(rolled.contains("\"revision\":3"), rolled);

        String afterRollback = bodyOf(get(admin, "/api/prompts/common-rules"));
        assertTrue(afterRollback.contains("\"currentVersionNo\":1"), afterRollback);

        assertEquals(
                409,
                deleteRaw(admin, "/api/prompts/common-rules?revision=2").statusCode());
        String cleared = bodyOf(deleteRaw(admin, "/api/prompts/common-rules?revision=3"));
        assertTrue(cleared.contains("\"cleared\":true"), cleared);

        String detail = bodyOf(get(admin, "/api/prompts/common-rules"));
        assertTrue(detail.contains("\"revision\":0"), detail);
        assertTrue(detail.contains("\"body\":\"\""), detail);

        String audit = bodyOf(get(admin, "/api/audit?size=100&keyword=prompt"));
        assertTrue(audit.contains("\"action\":\"prompt.save\""), audit);
        assertTrue(audit.contains("\"action\":\"prompt.rollback\""), audit);
        assertTrue(audit.contains("\"action\":\"prompt.clear\""), audit);
    }

    private void createHr(HttpClient admin, String username, String password) throws Exception {
        String body =
                """
                {"username":"%s","display_name":"%s","password":"%s","role_code":"HR"}
                """
                        .formatted(username, username, password);
        get(admin, "/api/admin/roles");
        String created = post(admin, "/api/admin/users", body);
        assertTrue(created.contains("\"username\":\"" + username + "\""), created);
    }

    private static String escaped(String text) {
        return text.replace("\n", "\\n").replace("\"", "\\\"");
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

    private String bodyOf(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return send(client, path, "GET", null);
    }

    private HttpResponse<String> getRaw(HttpClient client, String path) throws Exception {
        return get(client, path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String post(HttpClient client, String path, String body) throws Exception {
        HttpResponse<String> response = postRaw(client, path, body);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpResponse<String> postRaw(HttpClient client, String path, String body)
            throws Exception {
        return send(client, path, "POST", body);
    }

    private HttpResponse<String> putRaw(HttpClient client, String path, String body)
            throws Exception {
        return send(client, path, "PUT", body);
    }

    private HttpResponse<String> deleteRaw(HttpClient client, String path) throws Exception {
        return send(client, path, "DELETE", null);
    }

    private HttpResponse<String> send(HttpClient client, String path, String method, String body)
            throws Exception {
        HttpRequest.BodyPublisher publisher =
                body == null || body.isEmpty()
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                        .header("Content-Type", "application/json")
                        .method(method, publisher);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("payroll-prompt-admin-");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建测试输出目录", e);
        }
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
