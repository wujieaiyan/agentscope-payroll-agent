package io.agentscope.examples.payroll.ops;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/** 本地假 Prometheus：按路径与查询参数返回固定响应，并记录请求供断言。 */
public final class FakePrometheusServer implements AutoCloseable {

    public record Reply(int status, String body, long delayMillis) {

        public static Reply json(String body) {
            return new Reply(200, body, 0);
        }
    }

    public record Recorded(String path, Map<String, String> params, String authorization) {}

    private final HttpServer server;
    private final ExecutorService executor;
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger count = new AtomicInteger();
    private volatile BiFunction<String, Map<String, String>, Reply> responder;

    private FakePrometheusServer(BiFunction<String, Map<String, String>, Reply> responder)
            throws IOException {
        this.responder = responder;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.executor = Executors.newFixedThreadPool(4);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public static FakePrometheusServer start() {
        return start(success());
    }

    public static FakePrometheusServer start(
            BiFunction<String, Map<String, String>, Reply> responder) {
        try {
            return new FakePrometheusServer(responder);
        } catch (IOException e) {
            throw new IllegalStateException("无法启动假 Prometheus", e);
        }
    }

    public static BiFunction<String, Map<String, String>, Reply> success() {
        return (path, params) -> {
            if (path.startsWith("/api/v1/label/")) {
                return Reply.json(
                        "{\"status\":\"success\",\"data\":[\"payroll-1\",\"payroll-2\"]}");
            }
            if (path.equals("/api/v1/query")) {
                return Reply.json(vector());
            }
            return Reply.json(matrix(2));
        };
    }

    public static String matrix(int pointCount) {
        StringBuilder values = new StringBuilder("[");
        for (int index = 0; index < pointCount; index++) {
            if (index > 0) {
                values.append(',');
            }
            values.append('[').append(1_700_000_000L + index * 60L).append(",\"").append(index).append("\"]");
        }
        values.append(']');
        return """
                {"status":"success","data":{"resultType":"matrix","result":[
                  {"metric":{"instance":"payroll-1","job":"payroll","deployment_mode":"single","path":"reply"},
                   "values":%s}
                ]}}
                """
                .formatted(values);
    }

    public static String vector() {
        return """
                {"status":"success","data":{"resultType":"vector","result":[
                  {"metric":{"instance":"payroll-1","job":"payroll","deployment_mode":"single","status":"ok"},
                   "value":[1700000000,"3"]},
                  {"metric":{"instance":"payroll-2","job":"payroll","deployment_mode":"cluster","status":"degraded"},
                   "value":[1700000000,"7"]}
                ]}}
                """;
    }

    public void setResponder(BiFunction<String, Map<String, String>, Reply> responder) {
        this.responder = responder;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    public int requestCount() {
        return count.get();
    }

    public List<Recorded> requests() {
        return List.copyOf(requests);
    }

    private void handle(HttpExchange exchange) throws IOException {
        count.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        Map<String, String> params = parse(exchange.getRequestURI().getRawQuery());
        requests.add(
                new Recorded(
                        path,
                        params,
                        exchange.getRequestHeaders().getFirst("Authorization")));
        Reply reply = responder.apply(path, params);
        if (reply.delayMillis() > 0) {
            try {
                Thread.sleep(reply.delayMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] bytes =
                reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static Map<String, String> parse(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            int separator = pair.indexOf('=');
            if (separator < 0) {
                continue;
            }
            String key = URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8);
            String value = URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8);
            params.put(key, value);
        }
        return params;
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
