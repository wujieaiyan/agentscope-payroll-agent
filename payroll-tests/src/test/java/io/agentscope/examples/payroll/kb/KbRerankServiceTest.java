package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KbRerankServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    @DisplayName("启发式分数与历史公式一致")
    void heuristicMatchesLegacyFormula() {
        List<RerankProvider.Candidate> candidates =
                List.of(
                        new RerankProvider.Candidate("1", "第三章/休假", "年假五天", 0.5),
                        new RerankProvider.Candidate("2", "年假/历史", "福利申请", 0.9));

        RerankProvider.Result result = new HeuristicRerankProvider().rerank("年假", candidates);

        assertEquals(RerankProvider.Status.OK, result.status());
        assertEquals(0.65, result.scores()[0], 1e-9);
        assertEquals(0.68, result.scores()[1], 1e-9);
    }

    @Test
    @DisplayName("TEI 一次批量请求，logit 经 sigmoid 映射到 0..1")
    void teiMapsScoresAndSendsSingleBatch() throws IOException {
        AtomicReference<String> captured = new AtomicReference<>();
        String baseUrl =
                start(
                        exchange -> {
                            captured.set(
                                    new String(
                                            exchange.getRequestBody().readAllBytes(),
                                            StandardCharsets.UTF_8));
                            respond(exchange, 200, "[{\"index\":0,\"score\":-2.0},{\"index\":1,\"score\":2.0}]");
                        });
        KbRerankService service = teiService(baseUrl, 500, 3, 1200);

        KbRerankService.Outcome outcome = service.rerank("年假", candidates());

        assertEquals("tei", outcome.provider());
        assertTrue(outcome.applied());
        assertFalse(outcome.degraded());
        assertEquals(0.119202922, outcome.scores()[0], 1e-6);
        assertEquals(0.880797078, outcome.scores()[1], 1e-6);
        assertEquals(1, requests.get());
        assertTrue(captured.get().contains("\"raw_scores\":true"));
        assertTrue(captured.get().contains("\"truncate\":true"));
        assertTrue(captured.get().contains("第三章/休假"));
        assertTrue(captured.get().contains("第四章/福利"));
    }

    @Test
    @DisplayName("TEI 超时回退启发式且不抛异常")
    void timeoutFallsBackToHeuristic() throws IOException {
        String baseUrl =
                start(
                        exchange -> {
                            exchange.getRequestBody().readAllBytes();
                            sleep(800);
                            respond(exchange, 200, "[{\"index\":0,\"score\":1.0}]");
                        });
        KbRerankService service = teiService(baseUrl, 300, 3, 1200);

        long started = System.currentTimeMillis();
        KbRerankService.Outcome outcome = service.rerank("年假", candidates());
        long elapsed = System.currentTimeMillis() - started;

        assertTrue(outcome.degraded());
        assertEquals("tei>heuristic", outcome.provider());
        assertTrue(elapsed < 2000, "超时降级不应超过两秒，实际 " + elapsed);
        assertEquals(0.65, outcome.scores()[0], 1e-9);
    }

    @Test
    @DisplayName("TEI 返回 5xx 时回退启发式")
    void httpErrorFallsBack() throws IOException {
        String baseUrl = start(exchange -> respond(exchange, 502, "{}"));
        KbRerankService service = teiService(baseUrl, 500, 3, 1200);

        KbRerankService.Outcome outcome = service.rerank("年假", candidates());

        assertTrue(outcome.degraded());
        assertEquals("tei>heuristic", outcome.provider());
        assertTrue(outcome.reason().contains("502"));
    }

    @Test
    @DisplayName("响应缺 index 时按降级处理，不猜测分数")
    void malformedResponseFallsBack() throws IOException {
        String baseUrl = start(exchange -> respond(exchange, 200, "[{\"index\":0,\"score\":1.0}]"));
        KbRerankService service = teiService(baseUrl, 500, 3, 1200);

        KbRerankService.Outcome outcome = service.rerank("年假", candidates());

        assertTrue(outcome.degraded());
        assertEquals("tei>heuristic", outcome.provider());
    }

    @Test
    @DisplayName("连续失败打开熔断，冷却期内不再发起请求")
    void breakerOpensAfterThreshold() throws IOException {
        String baseUrl = start(exchange -> respond(exchange, 500, "{}"));
        KbRerankService service = teiService(baseUrl, 500, 3, 1200);

        service.rerank("年假", candidates());
        service.rerank("年假", candidates());
        service.rerank("年假", candidates());
        KbRerankService.Outcome outcome = service.rerank("年假", candidates());

        assertEquals(3, requests.get());
        assertEquals("heuristic(breaker)", outcome.provider());
        assertTrue(outcome.degraded());
    }

    @Test
    @DisplayName("候选文本按 max-chars 截断并计数")
    void truncatesCandidateText() throws IOException {
        AtomicReference<String> captured = new AtomicReference<>();
        String baseUrl =
                start(
                        exchange -> {
                            captured.set(
                                    new String(
                                            exchange.getRequestBody().readAllBytes(),
                                            StandardCharsets.UTF_8));
                            respond(exchange, 200, "[{\"index\":0,\"score\":1.0}]");
                        });
        KbRerankService service = teiService(baseUrl, 500, 3, 200);
        List<RerankProvider.Candidate> longCandidate =
                List.of(new RerankProvider.Candidate("1", "", "年".repeat(300), 0.5));

        KbRerankService.Outcome outcome = service.rerank("年假", longCandidate);

        assertEquals(1, outcome.truncated());
        assertTrue(captured.get().contains("年".repeat(200)));
        assertFalse(captured.get().contains("年".repeat(201)));
    }

    @Test
    @DisplayName("无候选时不调用 TEI")
    void emptyCandidatesAreSkipped() {
        KbRerankService service =
                new KbRerankService(teiSettings("http://127.0.0.1:1", 500, 3, 1200), MAPPER);

        KbRerankService.Outcome outcome = service.rerank("年假", List.of());

        assertFalse(outcome.applied());
        assertEquals("", outcome.provider());
        assertEquals(0, requests.get());
    }

    @Test
    @DisplayName("provider=heuristic 时不创建 HTTP 客户端、不走网络")
    void heuristicProviderDoesNotUseHttp() {
        KbRerankSettings settings =
                new KbRerankSettings(
                        "heuristic", "http://127.0.0.1:1", "local-hash-rerank", 500, 200, 1200, 20,
                        3, 30);
        KbRerankService service = new KbRerankService(settings, MAPPER);

        KbRerankService.Outcome outcome = service.rerank("年假", candidates());

        assertEquals("heuristic", outcome.provider());
        assertEquals("local-hash-rerank", outcome.modelId());
        assertEquals(0, requests.get());
    }

    @Test
    @DisplayName("非法配置在构造期失败并指出字段")
    void invalidSettingsFailFast() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        new KbRerankSettings(
                                "bogus", "", "m", 500, 200, 1200, 20, 3, 30));
        assertThrows(
                IllegalStateException.class,
                () ->
                        new KbRerankSettings(
                                "tei", " ", "m", 500, 200, 1200, 20, 3, 30));
        assertThrows(
                IllegalStateException.class,
                () ->
                        new KbRerankSettings(
                                "tei", "http://127.0.0.1:1", "m", 300, 500, 1200, 20, 3, 30));
        assertThrows(
                IllegalStateException.class,
                () ->
                        new KbRerankSettings(
                                "heuristic", "", "m", 50, 50, 1200, 20, 3, 30));
    }

    private KbRerankService teiService(
            String baseUrl, int timeoutMs, int breakerFailures, int maxChars) {
        return new KbRerankService(
                teiSettings(baseUrl, timeoutMs, breakerFailures, maxChars), MAPPER);
    }

    private static KbRerankSettings teiSettings(
            String baseUrl, int timeoutMs, int breakerFailures, int maxChars) {
        return new KbRerankSettings(
                "tei",
                baseUrl,
                "BAAI/bge-reranker-v2-m3",
                timeoutMs,
                Math.min(200, timeoutMs),
                maxChars,
                20,
                breakerFailures,
                30);
    }

    private static List<RerankProvider.Candidate> candidates() {
        return List.of(
                new RerankProvider.Candidate("1", "第三章/休假", "年假五天", 0.5),
                new RerankProvider.Candidate("2", "第四章/福利", "福利申请", 0.9));
    }

    private String start(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/rerank",
                exchange -> {
                    requests.incrementAndGet();
                    handler.handle(exchange);
                });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}