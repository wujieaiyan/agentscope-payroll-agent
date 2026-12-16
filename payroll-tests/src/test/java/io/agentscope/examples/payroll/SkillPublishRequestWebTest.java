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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * G4 技能发布双人复核的管理接口（{@code payroll.skill.publish.approval=on}）。
 *
 * <p>用 db 源跑真库真接口：提交人只有 {@code skill:manage}，审批权 {@code skill:approve} 只在管理员手里，
 * 所以整条链（暂存 → 待审列表 → 通过/驳回/撤回）都经过真实权限与审计，而不是 mock 出来的分支。
 */
@SpringBootTest(
        classes = PayrollWebApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
class SkillPublishRequestWebTest {

    private static final Path OUTPUT_DIR = tempDir();
    private static final Path BLOB_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("skill-publish-web");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);
    private static final String ADMIN_PASSWORD = "Publish@Admin123";
    private static final String EDITOR_PASSWORD = "Publish@Editor123";
    private static final String CHIEF_PASSWORD = "Publish@Chief123";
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
        registry.add("payroll.skill.publish.approval", () -> "on");
    }

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("列表回显复核开关；待审列表只认 skill:approve")
    void exposesApprovalFlagAndGuardsList() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        setupUsers(admin);

        String list = bodyOf(get(admin, "/api/admin/skills"));
        assertTrue(list.contains("\"publishApproval\":true"), list);

        HttpClient editor = newClient();
        login(editor, "pub-editor", EDITOR_PASSWORD);
        assertEquals(
                403,
                get(editor, "/api/admin/skills/publish-requests").statusCode(),
                "提交人只有 skill:manage，不能看待审列表");
        String pending = bodyOf(get(admin, "/api/admin/skills/publish-requests"));
        assertTrue(pending.contains("\"enabled\":true"), pending);
        assertTrue(pending.contains("\"requests\":[]"), pending);
    }

    @Test
    @DisplayName("暂存不改线上正文；审批通过才前移版本并 bump revision，全程审计留痕")
    void submitApproveLifecycle() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        setupUsers(admin);
        HttpClient editor = newClient();
        login(editor, "pub-editor", EDITOR_PASSWORD);

        createSkill(editor, "pub-life", "初版描述", body("初版"));
        String detail = bodyOf(get(editor, "/api/admin/skills/pub-life"));
        assertTrue(detail.contains("\"revision\":\"1\""), detail);

        String staged =
                bodyOf(put(editor, "/api/admin/skills/pub-life?revision=1", skillInput("二版描述", body("二版"))));
        assertTrue(staged.contains("\"pendingApproval\":true"), staged);
        assertTrue(staged.contains("\"targetVersionNo\":2"), staged);
        assertTrue(staged.contains("\"submittedBy\":\"pub-editor\""), staged);

        String stillLive = bodyOf(get(editor, "/api/admin/skills/pub-life"));
        assertTrue(stillLive.contains(escaped(body("初版"))), "审批前线上正文不能变");
        assertTrue(stillLive.contains("\"revision\":\"1\""), stillLive);
        assertTrue(stillLive.contains("\"versionNo\":1"), stillLive);

        String pending = bodyOf(get(admin, "/api/admin/skills/publish-requests"));
        long requestId = requestIdOf(pending);
        assertEquals(1, countOccurrences(pending, "\"state\":\"PENDING\""), pending);

        String approved =
                bodyOf(
                        post(
                                admin,
                                "/api/admin/skills/publish-requests/" + requestId + "/approve?revision=1",
                                ""));
        assertTrue(approved.contains("\"state\":\"APPROVED\""), approved);
        assertTrue(approved.contains("\"reviewedBy\":\"admin\""), approved);

        String after = bodyOf(get(editor, "/api/admin/skills/pub-life"));
        assertTrue(after.contains(escaped(body("二版"))), after);
        assertTrue(after.contains("\"revision\":\"2\""), after);
        assertTrue(after.contains("\"versionNo\":2"), after);
        assertTrue(
                bodyOf(get(admin, "/api/admin/skills/publish-requests"))
                        .contains("\"requests\":[]"),
                "通过后不能再挂待审");

        String audit = bodyOf(get(admin, "/api/audit?size=100&keyword=skill.publish"));
        assertTrue(audit.contains("\"action\":\"skill.publish.submit\""), audit);
        assertTrue(audit.contains("\"action\":\"skill.publish.approve\""), audit);
    }

    @Test
    @DisplayName("提交人不能审批自己的请求，也不能驳回；撤回只有提交人能做")
    void separationOfDuties() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        setupUsers(admin);
        HttpClient chief = newClient();
        login(chief, "pub-chief", CHIEF_PASSWORD);

        createSkill(chief, "pub-self", "初版描述", body("初版"));
        bodyOf(put(chief, "/api/admin/skills/pub-self?revision=1", skillInput("二版描述", body("二版"))));
        long requestId =
                requestIdOf(bodyOf(get(chief, "/api/admin/skills/publish-requests")));

        HttpResponse<String> selfApprove =
                post(chief, "/api/admin/skills/publish-requests/" + requestId + "/approve?revision=1", "");
        assertEquals(403, selfApprove.statusCode(), selfApprove.body());
        assertTrue(selfApprove.body().contains("不能审批自己提交的发布请求"), selfApprove.body());
        assertEquals(
                403,
                post(
                                chief,
                                "/api/admin/skills/publish-requests/" + requestId + "/reject",
                                "{\"note\":\"自审\"}")
                        .statusCode());

        HttpResponse<String> foreignWithdraw =
                delete(admin, "/api/admin/skills/publish-requests/" + requestId);
        assertEquals(403, foreignWithdraw.statusCode(), foreignWithdraw.body());
        assertTrue(foreignWithdraw.body().contains("只能撤回自己提交的发布请求"), foreignWithdraw.body());

        String withdrawn =
                bodyOf(delete(chief, "/api/admin/skills/publish-requests/" + requestId));
        assertTrue(withdrawn.contains("\"state\":\"WITHDRAWN\""), withdrawn);
        assertTrue(
                bodyOf(get(admin, "/api/admin/skills/publish-requests")).contains("\"requests\":[]"));
    }

    @Test
    @DisplayName("驳回必须填原因；驳回与 409 都不改线上版本")
    void rejectAndStaleRevision() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        setupUsers(admin);
        HttpClient editor = newClient();
        login(editor, "pub-editor", EDITOR_PASSWORD);

        createSkill(editor, "pub-rej", "初版描述", body("初版"));
        bodyOf(put(editor, "/api/admin/skills/pub-rej?revision=1", skillInput("二版描述", body("二版"))));
        long requestId = requestIdOf(bodyOf(get(admin, "/api/admin/skills/publish-requests")));

        HttpResponse<String> noNote =
                post(admin, "/api/admin/skills/publish-requests/" + requestId + "/reject", "{}");
        assertEquals(400, noNote.statusCode(), noNote.body());
        assertTrue(noNote.body().contains("驳回发布必须填写原因"), noNote.body());

        HttpResponse<String> stale =
                put(
                        editor,
                        "/api/admin/skills/pub-rej?revision=9",
                        skillInput("三版描述", body("三版")));
        assertEquals(409, stale.statusCode(), stale.body());

        String rejected =
                bodyOf(
                        post(
                                admin,
                                "/api/admin/skills/publish-requests/" + requestId + "/reject",
                                "{\"note\":\"口径不对\"}"));
        assertTrue(rejected.contains("\"state\":\"REJECTED\""), rejected);
        assertTrue(rejected.contains("\"reviewNote\":\"口径不对\""), rejected);

        String stillLive = bodyOf(get(editor, "/api/admin/skills/pub-rej"));
        assertTrue(stillLive.contains(escaped(body("初版"))), stillLive);
        assertTrue(stillLive.contains("\"revision\":\"1\""), stillLive);
    }

    private void setupUsers(HttpClient admin) throws Exception {
        createRole(admin, "PUB_EDITOR", "技能编辑", "[\"skill:manage\"]");
        createRole(admin, "PUB_CHIEF", "技能首席", "[\"skill:manage\",\"skill:approve\"]");
        createUser(admin, "pub-editor", EDITOR_PASSWORD, "PUB_EDITOR");
        createUser(admin, "pub-chief", CHIEF_PASSWORD, "PUB_CHIEF");
    }

    /** 同一 Spring 上下文里多个用例共用角色与用户；重复创建视为已就绪。 */
    private void createRole(HttpClient admin, String code, String name, String permissionsJson)
            throws Exception {
        String body =
                """
                {"code":"%s","name":"%s","description":"G4 测试角色","permissions":%s}
                """
                        .formatted(code, name, permissionsJson);
        HttpResponse<String> response = post(admin, "/api/admin/roles", body);
        if (response.statusCode() == 400 && response.body().contains("已存在")) {
            return;
        }
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"code\":\"" + code + "\""), response.body());
    }

    private void createUser(HttpClient admin, String username, String password, String roleCode)
            throws Exception {
        String body =
                """
                {"username":"%s","display_name":"%s","password":"%s","role_code":"%s"}
                """
                        .formatted(username, username, password, roleCode);
        HttpResponse<String> response = post(admin, "/api/admin/users", body);
        if (response.statusCode() == 400 && response.body().contains("已存在")) {
            return;
        }
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"username\":\"" + username + "\""), response.body());
    }

    private void createSkill(HttpClient client, String id, String description, String content)
            throws Exception {
        String created = bodyOf(post(client, "/api/admin/skills", skillInput(description, content, id)));
        assertTrue(created.contains("\"id\":\"" + id + "\""), created);
    }

    private static String skillInput(String description, String content) {
        return skillInput(description, content, null);
    }

    private static String skillInput(String description, String content, String id) {
        StringBuilder json = new StringBuilder("{");
        if (id != null) {
            json.append("\"id\":\"").append(id).append("\",");
        }
        json.append("\"description\":\"").append(escaped(description)).append("\",")
                .append("\"content\":\"").append(escaped(content)).append("\",")
                .append("\"executionEnabled\":false,\"changeNote\":\"测试变更\"}");
        return json.toString();
    }

    private static long requestIdOf(String payload) {
        Matcher matcher = Pattern.compile("\"requestId\":(\\d+)").matcher(payload);
        assertTrue(matcher.find(), "响应里没有 pending 请求：" + payload);
        return Long.parseLong(matcher.group(1));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = text.indexOf(needle);
        while (index >= 0) {
            count++;
            index = text.indexOf(needle, index + needle.length());
        }
        return count;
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
            return Files.createTempDirectory("payroll-skill-publish-web-");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建测试目录", e);
        }
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
