package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.JdbcChatStore;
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
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
class ChatSearchWebTest {

    private static final Path OUTPUT_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("chat-search-web");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);
    private static final String ADMIN_PASSWORD = "ChatSearch@Test123";
    private static final Pattern SESSION_ID = Pattern.compile("\"id\":(\\d+)");

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.output-dir", () -> OUTPUT_DIR.toString());
        registry.add("payroll.auth.enabled", () -> "true");
        registry.add("payroll.auth.force-password-change", () -> "false");
        registry.add("payroll.auth.admin-password", () -> ADMIN_PASSWORD);
    }

    @LocalServerPort
    private int port;

    @Autowired private JdbcChatStore chatStore;

    @Test
    @DisplayName("会话检索：匿名 401、空关键词 400、字段 snake_case")
    void searchRequiresLoginAndKeyword() throws Exception {
        assertEquals(401, getRaw(newClient(), "/api/chat/sessions/search?q=工资").statusCode());

        HttpClient viewer = viewerClient("viewer_search", "viewer-search-pass");
        HttpResponse<String> blank = getRaw(viewer, "/api/chat/sessions/search?q=%20");
        assertEquals(400, blank.statusCode(), blank.body());
        assertTrue(blank.body().contains("请输入搜索关键词"), blank.body());

        long sessionId = createSession(viewer, "十月工资核算说明");
        chatStore.append(sessionId, JdbcChatStore.ROLE_USER, "十月工资核算怎么操作", List.of(), "test");

        String body = get(viewer, "/api/chat/sessions/search?q=" + encode("十月工资核算"));
        assertTrue(body.contains("\"status\":\"OK\""), body);
        assertTrue(body.contains("\"items\":["), body);
        assertTrue(body.contains("\"has_more\":false"), body);
        assertTrue(body.contains("\"title\":\"十月工资核算说明\""), body);
        assertTrue(body.contains("\"created_at\""), body);
        assertTrue(body.contains("\"updated_at\""), body);
        assertTrue(body.contains("\"message_count\":1"), body);
        assertTrue(body.contains("\"match_count\":1"), body);
        assertTrue(body.contains("\"title_matched\":true"), body);
        assertTrue(body.contains("\"message_id\""), body);
        assertTrue(body.contains("\"role\":\"USER\""), body);
        assertTrue(body.contains("\"snippet\""), body);
        assertFalse(body.contains("createdAt"), body);
        assertFalse(body.contains("titleMatched"), body);
    }

    @Test
    @DisplayName("检索不跨用户：只能命中自己的会话")
    void searchIsIsolatedPerUser() throws Exception {
        HttpClient alice = viewerClient("viewer_alice", "viewer-alice-pass");
        HttpClient bob = viewerClient("viewer_bob", "viewer-bob-pass");
        long aliceSession = createSession(alice, "alice 的奖金方案");
        chatStore.append(aliceSession, JdbcChatStore.ROLE_USER, "奖金方案细节", List.of(), "test");
        long bobSession = createSession(bob, "bob 的奖金方案");
        chatStore.append(bobSession, JdbcChatStore.ROLE_USER, "奖金方案细节", List.of(), "test");

        String aliceBody = get(alice, "/api/chat/sessions/search?q=" + encode("奖金方案"));
        assertTrue(aliceBody.contains("\"id\":" + aliceSession + ","), aliceBody);
        assertFalse(aliceBody.contains("\"id\":" + bobSession + ","), aliceBody);

        String bobBody = get(bob, "/api/chat/sessions/search?q=" + encode("奖金方案"));
        assertTrue(bobBody.contains("\"id\":" + bobSession + ","), bobBody);
        assertFalse(bobBody.contains("\"id\":" + aliceSession + ","), bobBody);
    }

    @Test
    @DisplayName("limit 夹取到 1–50，超长关键词返回 400")
    void limitIsClampedAndKeywordIsBounded() throws Exception {
        HttpClient viewer = viewerClient("viewer_limit", "viewer-limit-pass");
        createSession(viewer, "规则一");
        chatStore.append(
                createSession(viewer, "规则二"), JdbcChatStore.ROLE_USER, "规则正文二", List.of(), "test");
        chatStore.append(
                createSession(viewer, "规则三"), JdbcChatStore.ROLE_USER, "规则正文三", List.of(), "test");

        String zero = get(viewer, "/api/chat/sessions/search?q=" + encode("规则") + "&limit=0");
        assertEquals(1, countResults(zero), zero);
        assertTrue(zero.contains("\"has_more\":true"), zero);

        String large =
                get(viewer, "/api/chat/sessions/search?q=" + encode("规则") + "&limit=999");
        assertEquals(3, countResults(large), large);
        assertTrue(large.contains("\"has_more\":false"), large);

        String tooLong = "长".repeat(65);
        HttpResponse<String> rejected =
                getRaw(viewer, "/api/chat/sessions/search?q=" + encode(tooLong));
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertTrue(rejected.body().contains("关键词过长"), rejected.body());
    }

    private HttpClient viewerClient(String username, String password) throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        String body =
                """
                {"username":"%s","display_name":"检索访客","password":"%s","role_code":"VIEWER"}
                """
                        .formatted(username, password);
        HttpResponse<String> created = post(admin, "/api/admin/users", body);
        assertEquals(200, created.statusCode(), created.body());

        HttpClient viewer = newClient();
        login(viewer, username, password);
        return viewer;
    }

    private long createSession(HttpClient client, String title) throws Exception {
        HttpResponse<String> response =
                post(client, "/api/chat/sessions", "{\"title\":\"" + title + "\"}");
        assertEquals(200, response.statusCode(), response.body());
        Matcher matcher = SESSION_ID.matcher(response.body());
        assertTrue(matcher.find(), response.body());
        return Long.parseLong(matcher.group(1));
    }

    private static int countResults(String body) {
        int count = 0;
        int index = 0;
        while ((index = body.indexOf("\"title_matched\"", index)) >= 0) {
            count++;
            index += 1;
        }
        return count;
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

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("payroll-chat-search-");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建测试输出目录", e);
        }
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
