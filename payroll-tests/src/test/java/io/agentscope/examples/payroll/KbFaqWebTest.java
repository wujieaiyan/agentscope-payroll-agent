package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** FAQ 管理接口 HTTP 契约：无权限 403、跨系列越权、乐观锁 409 与重复词条 409、审计不落正文。 */
@SpringBootTest(
        classes = PayrollWebApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
class KbFaqWebTest {

    private static final String ADMIN_PASSWORD = "kb-faq-web-admin";
    private static final Path OUTPUT_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("kb-faq-web");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);
    private static final String ANSWER = "员工年假按工龄计算，满一年 5 天。";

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
        registry.add("payroll.kb.es-enabled", () -> "false");
        registry.add("payroll.kb.embedding-base-url", () -> "http://127.0.0.1:1");
        registry.add("payroll.kb.answer-enabled", () -> "false");
        registry.add("payroll.kb.faq.mode", () -> "off");
    }

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("FAQ 接口：读权限列表、写权限 403、跨系列越权、乐观锁与重复词条 409、审计不落正文")
    void enforcesFaqContract() throws Exception {
        HttpClient admin = newClient();
        login(admin, "admin", ADMIN_PASSWORD);
        long deptId = firstDepartmentId(admin);
        long seriesA = createSeries(admin, deptId, "FAQ制度库A");
        long seriesB = createSeries(admin, deptId, "FAQ制度库B");

        String suffix = UUID.randomUUID().toString().substring(0, 6);
        createUser(admin, "faq_reader_" + suffix, "faq-reader-pass", "VIEWER");
        createUser(admin, "faq_outsider_" + suffix, "faq-outside-pass", "VIEWER");
        long readerId = userId(admin, "faq_reader_" + suffix);
        post(
                admin,
                "/api/kb/series/" + seriesA + "/members",
                """
                {"subjectType":"USER","subjectIds":[%d],"role":"READER"}
                """
                        .formatted(readerId));
        HttpClient reader = newClient();
        login(reader, "faq_reader_" + suffix, "faq-reader-pass");
        HttpClient outsider = newClient();
        login(outsider, "faq_outsider_" + suffix, "faq-outside-pass");

        String created =
                post(
                        admin,
                        "/api/kb/series/" + seriesA + "/faqs",
                        """
                        {"question":"年假如何申请？","answer":"%s","status":"ACTIVE",
                         "aliases":["年假申请流程"]}
                        """
                                .formatted(ANSWER));
        assertTrue(created.contains("\"revision\":1"), created);
        assertTrue(created.contains("\"aliases\":[\"年假申请流程\"]"), created);
        long faqId = longField(created, "id");

        String audits = get(admin, "/api/audit?action=kb.faq.create");
        assertTrue(audits.contains("kb.faq.create"), audits);
        assertFalse(audits.contains(ANSWER), audits);

        assertEquals(403, getRaw(outsider, "/api/kb/series/" + seriesA + "/faqs").statusCode());
        assertEquals(403, getRaw(reader, "/api/kb/series/" + seriesB + "/faqs").statusCode());
        String readerList = get(reader, "/api/kb/series/" + seriesA + "/faqs");
        assertTrue(readerList.contains("年假如何申请？"), readerList);
        assertTrue(readerList.contains("\"total\":1"), readerList);
        assertEquals(
                403,
                postRaw(
                                reader,
                                "/api/kb/series/" + seriesA + "/faqs",
                                """
                                {"question":"病假如何申请？","answer":"病假答案"}
                                """)
                        .statusCode());

        assertEquals(
                409,
                postRaw(
                                admin,
                                "/api/kb/series/" + seriesA + "/faqs",
                                """
                                {"question":"病假如何申请？","answer":"病假答案",
                                 "aliases":["年假申请流程"]}
                                """)
                        .statusCode());

        String updated =
                put(
                        admin,
                        "/api/kb/series/" + seriesA + "/faqs/" + faqId + "?revision=1",
                        """
                        {"question":"年假怎么申请？","answer":"%s","status":"DISABLED",
                         "effectiveFrom":"2026-01-01","effectiveTo":"2026-12-31"}
                        """
                                .formatted(ANSWER));
        assertTrue(updated.contains("\"revision\":2"), updated);
        assertTrue(updated.contains("\"status\":\"DISABLED\""), updated);

        HttpResponse<String> stale =
                putRaw(
                        admin,
                        "/api/kb/series/" + seriesA + "/faqs/" + faqId + "?revision=1",
                        """
                        {"question":"年假怎么申请？","answer":"%s"}
                        """
                                .formatted(ANSWER));
        assertEquals(409, stale.statusCode(), stale.body());
        assertTrue(stale.body().contains("\"currentRevision\":\"2\""), stale.body());

        String seriesBFaq =
                post(
                        admin,
                        "/api/kb/series/" + seriesB + "/faqs",
                        """
                        {"question":"跨库问题？","answer":"跨库答案"}
                        """);
        long seriesBFaqId = longField(seriesBFaq, "id");
        assertEquals(
                400,
                putRaw(
                                admin,
                                "/api/kb/series/" + seriesA + "/faqs/" + seriesBFaqId + "?revision=1",
                                """
                                {"question":"改名","answer":"改答案"}
                                """)
                        .statusCode());
        assertEquals(
                409,
                deleteRaw(admin, "/api/kb/series/" + seriesA + "/faqs/" + faqId + "?revision=1")
                        .statusCode());
        assertEquals(
                200,
                deleteRaw(admin, "/api/kb/series/" + seriesA + "/faqs/" + faqId + "?revision=2")
                        .statusCode());
        assertTrue(
                get(admin, "/api/kb/series/" + seriesA + "/faqs").contains("\"total\":0"));

        String deleteAudit = get(admin, "/api/audit?action=kb.faq.delete");
        assertTrue(deleteAudit.contains("kb.faq.delete"), deleteAudit);
        assertFalse(deleteAudit.contains("年假"), deleteAudit);
    }

    private long createSeries(HttpClient admin, long deptId, String name) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String created =
                post(
                        admin,
                        "/api/kb/series",
                        """
                        {"name":"%s-%s","deptId":%d,"description":"FAQ 测试库",
                         "indexStrategy":"HYBRID","draft":false}
                        """
                                .formatted(name, suffix, deptId));
        return longField(created, "id");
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
        String created =
                post(
                        admin,
                        "/api/admin/users",
                        """
                        {"username":"%s","display_name":"%s","password":"%s","role_code":"%s"}
                        """
                                .formatted(username, username, password, role));
        assertTrue(created.contains("\"username\":\"" + username + "\""), created);
    }

    private long longField(String body, String field) {
        Matcher matcher = Pattern.compile("\"" + field + "\":(\\d+)").matcher(body);
        assertTrue(matcher.find(), body);
        return Long.parseLong(matcher.group(1));
    }

    private void login(HttpClient client, String username, String password) throws Exception {
        HttpResponse<String> response =
                send(
                        client,
                        "POST",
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
        return send(client, "POST", path, body);
    }

    private String put(HttpClient client, String path, String body) throws Exception {
        HttpResponse<String> response = putRaw(client, path, body);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpResponse<String> putRaw(HttpClient client, String path, String body)
            throws Exception {
        return send(client, "PUT", path, body);
    }

    private HttpResponse<String> deleteRaw(HttpClient client, String path) throws Exception {
        return send(client, "DELETE", path, null);
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, String body)
            throws Exception {
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(
                                                body, StandardCharsets.UTF_8));
        return client.send(
                builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("payroll-kb-faq-web-");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建测试输出目录", e);
        }
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
