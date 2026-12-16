package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

/** 账号↔员工绑定接口：一员工一账号、revision 乐观并发、权限门槛。 */
@SpringBootTest(
        classes = PayrollWebApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
class IdentityBindingWebTest {

    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("identity-binding");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);
    private static final String ADMIN_PASSWORD = "Identity@Admin1";
    private static final String HR_PASSWORD = "Identity@Hr1234";

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.auth.enabled", () -> "true");
        registry.add("payroll.auth.force-password-change", () -> "false");
        registry.add("payroll.auth.admin-password", () -> ADMIN_PASSWORD);
    }

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("管理员绑定员工后可检索到，解除绑定后状态回到 NONE")
    void bindsAndRevokes() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        createUser(admin, "identity-bind-1", HR_PASSWORD);
        long userId = userId(admin, "identity-bind-1");

        String bound = bind(admin, userId, "EMP001", null);
        assertTrue(bound.contains("\"binding_status\":\"ACTIVE\""), bound);
        assertTrue(bound.contains("\"revision\":1"), bound);

        String list = get(admin, "/api/admin/identity/bindings?query=identity-bind-1");
        assertTrue(list.contains("\"employee_id\":\"EMP001\""), list);
        assertTrue(list.contains("\"binding_status\":\"ACTIVE\""), list);
        assertTrue(list.contains("\"revision\":1"), list);

        String revoked = delete(admin, "/api/admin/identity/bindings/" + userId + "?revision=1");
        assertTrue(revoked.contains("\"binding_status\":\"NONE\""), revoked);

        String after = get(admin, "/api/admin/identity/bindings?query=identity-bind-1");
        assertTrue(after.contains("\"binding_status\":\"NONE\""), after);
    }

    @Test
    @DisplayName("revision 过期返回 409 并回传 currentRevision")
    void rejectsStaleRevision() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        createUser(admin, "identity-bind-2", HR_PASSWORD);
        long userId = userId(admin, "identity-bind-2");

        bind(admin, userId, "EMP002", null);
        String second = bind(admin, userId, "EMP002", 1L);
        assertTrue(second.contains("\"revision\":2"), second);

        HttpResponse<String> stale = putRaw(admin, userId, "EMP002", 1L);
        assertEquals(409, stale.statusCode(), stale.body());
        assertTrue(stale.body().contains("\"currentRevision\":\"2\""), stale.body());
    }

    @Test
    @DisplayName("同一员工不能绑定两个账号，未知员工返回 409")
    void rejectsDuplicateEmployeeAndUnknown() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        createUser(admin, "identity-bind-3a", HR_PASSWORD);
        createUser(admin, "identity-bind-3b", HR_PASSWORD);
        long first = userId(admin, "identity-bind-3a");
        long second = userId(admin, "identity-bind-3b");

        bind(admin, first, "EMP003", null);
        HttpResponse<String> duplicate = putRaw(admin, second, "EMP003", null);
        assertEquals(409, duplicate.statusCode(), duplicate.body());
        assertTrue(duplicate.body().contains("已被账号"), duplicate.body());

        HttpResponse<String> unknown = putRaw(admin, second, "EMP999", null);
        assertEquals(409, unknown.statusCode(), unknown.body());
        assertTrue(unknown.body().contains("员工不存在"), unknown.body());
    }

    @Test
    @DisplayName("未绑定账号解除绑定返回 404，HR 无权访问绑定接口")
    void rejectsMissingBindingAndForbiddenRole() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        createUser(admin, "identity-bind-4", HR_PASSWORD);
        long userId = userId(admin, "identity-bind-4");

        HttpResponse<String> missing =
                send(admin, "/api/admin/identity/bindings/" + userId, "DELETE", null);
        assertEquals(404, missing.statusCode(), missing.body());

        HttpClient hr = newClient();
        login(hr, "identity-bind-4", HR_PASSWORD);
        HttpResponse<String> forbidden = send(hr, "/api/admin/identity/bindings", "GET", null);
        assertEquals(403, forbidden.statusCode(), forbidden.body());
    }

    private String bind(HttpClient client, long userId, String employeeId, Long revision)
            throws Exception {
        HttpResponse<String> response = putRaw(client, userId, employeeId, revision);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpResponse<String> putRaw(
            HttpClient client, long userId, String employeeId, Long revision) throws Exception {
        String body =
                "{\"employee_id\":\""
                        + employeeId
                        + "\",\"revision\":"
                        + (revision == null ? "null" : revision)
                        + "}";
        return send(client, "/api/admin/identity/bindings/" + userId, "PUT", body);
    }

    private void createUser(HttpClient admin, String username, String password) throws Exception {
        String body =
                """
                {"username":"%s","display_name":"%s","password":"%s","role_code":"HR"}
                """
                        .formatted(username, username, password);
        String created = post(admin, "/api/admin/users", body);
        assertTrue(created.contains("\"username\":\"" + username + "\""), created);
    }

    private long userId(HttpClient admin, String username) throws Exception {
        String body = get(admin, "/api/admin/users");
        int usernameIndex = body.indexOf("\"username\":\"" + username + "\"");
        assertTrue(usernameIndex >= 0, body);
        int objectStart = body.lastIndexOf('{', usernameIndex);
        Matcher matcher =
                Pattern.compile("\"id\":(\\d+)")
                        .matcher(body.substring(Math.max(0, objectStart), usernameIndex));
        assertTrue(matcher.find(), body);
        return Long.parseLong(matcher.group(1));
    }

    private void login(HttpClient client, String username, String password) throws Exception {
        HttpResponse<String> response =
                send(
                        client,
                        "/api/auth/login",
                        "POST",
                        "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
        assertEquals(200, response.statusCode(), response.body());
    }

    private HttpClient newClient() {
        CookieManager cookies = new CookieManager();
        cookies.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    private String get(HttpClient client, String path) throws Exception {
        HttpResponse<String> response = send(client, path, "GET", null);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private String post(HttpClient client, String path, String body) throws Exception {
        HttpResponse<String> response = send(client, path, "POST", body);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private String delete(HttpClient client, String path) throws Exception {
        HttpResponse<String> response = send(client, path, "DELETE", null);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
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

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
