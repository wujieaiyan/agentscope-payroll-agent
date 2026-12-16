package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/**
 * G4 关闭态即默认态：开关不配置时保存仍按「提交即生效」，复核接口只报未启用。
 *
 * <p>这是「上线 ≠ 生效」的验收面——不打开 {@code payroll.skill.publish.approval} 时，管理台行为必须与
 * 规格落地前逐字一致，否则升级当天所有技能保存都会变成待审。
 */
@SpringBootTest(
        classes = PayrollWebApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
class SkillPublishDegradedWebTest {

    private static final Path OUTPUT_DIR = tempDir();
    private static final Path BLOB_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("skill-publish-off-web");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);
    private static final String ADMIN_PASSWORD = "PublishOff@Admin123";
    private static final String RULES = "只允许引用工具返回的金额；写库前必须请求确认。".repeat(10);

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.output-dir", () -> OUTPUT_DIR.toString());
        registry.add("payroll.auth.enabled", () -> "true");
        registry.add("payroll.auth.force-password-change", () -> "false");
        registry.add("payroll.auth.admin-password", () -> ADMIN_PASSWORD);
        registry.add("payroll.skills.source", () -> "db");
        registry.add("payroll.skill.blob.root", () -> BLOB_DIR.toString());
        registry.add("payroll.skill.invalidation.poll-ms", () -> "0");
        // 不设置 payroll.skill.publish.approval：默认值必须是 off。
    }

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("默认关闭：保存即生效，待审列表为空且复核接口报未启用")
    void offKeepsLegacySavePath() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);

        String list = bodyOf(get(admin, "/api/admin/skills"));
        assertTrue(list.contains("\"publishApproval\":false"), list);

        String created =
                bodyOf(
                        post(
                                admin,
                                "/api/admin/skills",
                                skillInput("off-skill", "初版描述", body("初版"))));
        assertTrue(created.contains("\"id\":\"off-skill\""), created);

        String saved =
                bodyOf(
                        put(
                                admin,
                                "/api/admin/skills/off-skill?revision=1",
                                skillInput(null, "二版描述", body("二版"))));
        assertFalse(saved.contains("pendingApproval"), "关闭态不能出现待审响应：" + saved);
        assertTrue(saved.contains("\"revision\":\"2\""), saved);

        String detail = bodyOf(get(admin, "/api/admin/skills/off-skill"));
        assertTrue(detail.contains("\"revision\":\"2\""), detail);
        assertTrue(detail.contains("\"versionNo\":2"), detail);
        assertTrue(detail.contains(escaped(body("二版"))), "旧行为下保存后立即生效");

        String pending = bodyOf(get(admin, "/api/admin/skills/publish-requests"));
        assertTrue(pending.contains("\"enabled\":false"), pending);
        assertTrue(pending.contains("\"requests\":[]"), pending);

        HttpResponse<String> approve =
                post(admin, "/api/admin/skills/publish-requests/1/approve?revision=2", "");
        assertEquals(400, approve.statusCode(), approve.body());
        assertTrue(approve.body().contains("发布复核未启用"), approve.body());

        HttpResponse<String> withdraw = delete(admin, "/api/admin/skills/publish-requests/1");
        assertEquals(400, withdraw.statusCode(), withdraw.body());
        assertTrue(withdraw.body().contains("发布复核未启用"), withdraw.body());
    }

    private static String skillInput(String id, String description, String content) {
        StringBuilder json = new StringBuilder("{");
        if (id != null) {
            json.append("\"id\":\"").append(id).append("\",");
        }
        json.append("\"description\":\"").append(escaped(description)).append("\",")
                .append("\"content\":\"").append(escaped(content)).append("\",")
                .append("\"executionEnabled\":false,\"changeNote\":\"测试变更\"}");
        return json.toString();
    }

    private static String body(String marker) {
        return "## 角色\n\n薪酬测算助手\n\n## 规则\n\n" + marker + "：" + RULES;
    }

    private static String escaped(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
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

    private String bodyOf(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return send(client, path, "GET", null);
    }

    private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
        return send(client, path, "POST", body);
    }

    private HttpResponse<String> put(HttpClient client, String path, String body) throws Exception {
        return send(client, path, "PUT", body);
    }

    private HttpResponse<String> delete(HttpClient client, String path) throws Exception {
        return send(client, path, "DELETE", null);
    }

    private HttpResponse<String> send(HttpClient client, String path, String method, String body)
            throws Exception {
        HttpRequest.BodyPublisher publisher =
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .method(method, publisher);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("payroll-skill-publish-off-web-");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建测试目录", e);
        }
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
