package io.agentscope.examples.payroll.agent;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.service.EsMetrics;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 语义意图索引：ES 7.17 无 knn 检索，90 条种子规模下用 script_score 精确余弦，结果确定可快照。
 *
 * <p>索引按 {@code dim + 模型 digest + 种子指纹} 隔离，每份指纹各写各的索引；文档 ID 由指纹派生，
 * 同指纹并发重建是幂等覆盖。运行期不删除其它指纹的文档或索引，旧索引由离线清理任务回收。
 */
final class RouteIntentStore implements RouteIntentIndex {

    private static final Logger log = LoggerFactory.getLogger(RouteIntentStore.class);
    private static final String COSINE_SCRIPT = "cosineSimilarity(params.q, 'vector') + 1.0";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String index;
    private final int dim;
    private final ElasticsearchTransport transport;
    private final ElasticsearchClient client;
    private final RestClient restClient;

    RouteIntentStore(
            String esUrl, String username, String password, String index, int dim) {
        this.index = index;
        this.dim = dim;
        RestClientBuilder builder = RestClient.builder(HttpHost.create(esUrl));
        builder.setRequestConfigCallback(
                config -> config.setConnectTimeout(2000).setSocketTimeout(3000));
        if (username != null && !username.isBlank()) {
            CredentialsProvider credentials = new BasicCredentialsProvider();
            credentials.setCredentials(
                    AuthScope.ANY, new UsernamePasswordCredentials(username, password));
            builder.setHttpClientConfigCallback(
                    http -> http.setDefaultCredentialsProvider(credentials));
        }
        RestClient restClient = builder.build();
        this.restClient = restClient;
        this.transport = new RestClientTransport(restClient, new JacksonJsonpMapper());
        this.client = new ElasticsearchClient(transport);
    }

    /**
     * 指纹索引名：{@code payroll-route-intents-{dim}-{digest8}-{seed8}}。
     *
     * <p>显式传入的固定索引名只用于单实例回滚；多实例并存时固定名会重新触发互删。
     */
    static String indexName(int dim, String modelDigest, String seedFingerprint, String override) {
        if (override != null && !override.isBlank()) {
            return override.trim();
        }
        return "payroll-route-intents-"
                + dim
                + "-"
                + shortHash(modelDigest, "unknown")
                + "-"
                + shortHash(seedFingerprint, "unknown");
    }

    /** 取哈希前 8 位；剔除前缀与非十六进制字符后不足 8 位视为缺失。 */
    static String shortHash(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String cleaned =
                value.toLowerCase(Locale.ROOT)
                        .replaceFirst("^sha(256|1):", "")
                        .replaceAll("[^0-9a-f]", "");
        if (cleaned.length() < 8) {
            return fallback;
        }
        return cleaned.substring(0, 8);
    }

    @Override
    public boolean ping() {
        try {
            return client.ping().value();
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public void ensureIndex() {
        validateMapping();
        try {
            if (client.indices().exists(e -> e.index(index)).value()) {
                return;
            }
            client.indices().create(c -> c.index(index).withJson(new StringReader(mapping())));
            log.info("[知识库][语义] 已创建意图索引 {}（{} 维）", index, dim);
        } catch (IOException e) {
            throw new IllegalStateException("创建意图索引失败：" + e.getMessage(), e);
        }
    }

    /** 已存在的索引必须与配置维度一致；不一致直接拒绝启用，避免静默复用错误向量空间。 */
    private void validateMapping() {
        Response response;
        try {
            response = restClient.performRequest(new Request("GET", "/" + index + "/_mapping"));
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                return;
            }
            throw new IllegalStateException("读取意图索引 mapping 失败：" + e.getMessage(), e);
        } catch (IOException e) {
            throw new IllegalStateException("读取意图索引 mapping 失败：" + e.getMessage(), e);
        }
        try {
            String body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            JsonNode dims =
                    JSON.readTree(body)
                            .path(index)
                            .path("mappings")
                            .path("properties")
                            .path("vector")
                            .path("dims");
            if (!dims.isMissingNode() && dims.asInt() != dim) {
                throw new IllegalStateException(
                        "意图索引 mapping 维度不匹配：期望 " + dim + "，实际 " + dims.asInt());
            }
        } catch (IOException e) {
            throw new IllegalStateException("解析意图索引 mapping 失败：" + e.getMessage(), e);
        }
    }

    @Override
    public long count(String fingerprint, String model) {
        long startedAt = EsMetrics.start();
        try {
            return client.count(
                            c ->
                                    c.index(index)
                                            .query(
                                                    q ->
                                                            q.bool(
                                                                    b ->
                                                                            b.filter(term("label_version", fingerprint))
                                                                                    .filter(term("model", model)))))
                    .count();
        } catch (IOException e) {
            throw new IllegalStateException("统计意图索引失败：" + e.getMessage(), e);
        } finally {
            EsMetrics.record("search", startedAt);
        }
    }

    @Override
    public void replace(
            String fingerprint,
            String model,
            List<RouteIntentSeeds.Sample> samples,
            List<float[]> vectors) {
        if (samples.size() != vectors.size()) {
            throw new IllegalStateException("意图种子与向量数量不一致");
        }
        BulkResponse response;
        long startedAt = EsMetrics.start();
        try {
            response =
                    client.bulk(
                            b -> {
                                for (int i = 0; i < samples.size(); i++) {
                                    RouteIntentSeeds.Sample sample = samples.get(i);
                                    float[] vector = vectors.get(i);
                                    Map<String, Object> document = new HashMap<>();
                                    document.put("vector", toList(vector));
                                    document.put("label", sample.label());
                                    document.put("question", sample.question());
                                    document.put("label_version", fingerprint);
                                    document.put("model", model);
                                    String id = fingerprint + "-" + i;
                                    b.operations(
                                            op ->
                                                    op.index(
                                                            i2 ->
                                                                    i2.index(index)
                                                                            .id(id)
                                                                            .document(document)));
                                }
                                return b;
                            });
        } catch (IOException e) {
            throw new IllegalStateException("写入意图索引失败：" + e.getMessage(), e);
        } finally {
            EsMetrics.record("index", startedAt);
        }
        if (response.errors()) {
            throw new IllegalStateException("写入意图索引存在失败条目");
        }
        long refreshStartedAt = EsMetrics.start();
        try {
            client.indices().refresh(r -> r.index(index));
        } catch (IOException e) {
            throw new IllegalStateException("刷新意图索引失败：" + e.getMessage(), e);
        } finally {
            EsMetrics.record("refresh", refreshStartedAt);
        }
    }

    @Override
    public List<SemanticRouteClassifier.Hit> top(
            String fingerprint, String model, float[] vector, int limit) {
        SearchResponse<Map> response;
        long startedAt = EsMetrics.start();
        try {
            response =
                    client.search(
                            s ->
                                    s.index(index)
                                            .size(limit)
                                            .query(
                                                    q ->
                                                            q.scriptScore(
                                                                    ss ->
                                                                            ss.query(
                                                                                            f ->
                                                                                                    f.bool(
                                                                                                            b ->
                                                                                                                    b.filter(term("label_version", fingerprint))
                                                                                                                            .filter(term("model", model))))
                                                                                    .script(
                                                                                            sc ->
                                                                                                    sc.inline(
                                                                                                            in ->
                                                                                                                    in.source(COSINE_SCRIPT)
                                                                                                                            .params(
                                                                                                                                    "q",
                                                                                                                                    JsonData.of(
                                                                                                                                            toList(
                                                                                                                                                    vector))))))),
                            Map.class);
        } catch (IOException e) {
            throw new IllegalStateException("语义意图检索失败：" + e.getMessage(), e);
        } finally {
            EsMetrics.record("search", startedAt);
        }
        return toHits(response);
    }

    /** 单查询 collapse：每个 label 只回 top1，替代全量取回后的内存归并。 */
    @Override
    public List<SemanticRouteClassifier.Hit> topPerLabel(
            String fingerprint, String model, float[] vector, List<String> labels) {
        if (labels == null || labels.isEmpty()) {
            return List.of();
        }
        SearchResponse<Map> response;
        long startedAt = EsMetrics.start();
        try {
            response =
                    client.search(
                            s ->
                                    s.index(index)
                                            .size(labels.size())
                                            .collapse(c -> c.field("label"))
                                            .query(
                                                    q ->
                                                            q.scriptScore(
                                                                    ss ->
                                                                            ss.query(
                                                                                            f ->
                                                                                                    f.bool(
                                                                                                            b ->
                                                                                                                    b.filter(term("label_version", fingerprint))
                                                                                                                            .filter(term("model", model))))
                                                                                    .script(
                                                                                            sc ->
                                                                                                    sc.inline(
                                                                                                            in ->
                                                                                                                    in.source(COSINE_SCRIPT)
                                                                                                                            .params(
                                                                                                                                    "q",
                                                                                                                                    JsonData.of(
                                                                                                                                            toList(
                                                                                                                                                    vector))))))),
                            Map.class);
        } catch (IOException e) {
            throw new IllegalStateException("语义意图检索失败：" + e.getMessage(), e);
        } finally {
            EsMetrics.record("search", startedAt);
        }
        return toHits(response);
    }

    private static List<SemanticRouteClassifier.Hit> toHits(SearchResponse<Map> response) {
        List<SemanticRouteClassifier.Hit> hits = new ArrayList<>();
        for (Hit<Map> hit : response.hits().hits()) {
            Map source = hit.source();
            if (source == null || source.get("label") == null) {
                continue;
            }
            double cosine = (hit.score() == null ? 0 : hit.score()) - 1.0;
            hits.add(new SemanticRouteClassifier.Hit(source.get("label").toString(), cosine));
        }
        return hits;
    }

    private static Query term(String field, String value) {
        return Query.of(q -> q.term(t -> t.field(field).value(value)));
    }

    private String mapping() {
        return """
               {
                 "mappings": {
                   "properties": {
                     "vector":        { "type": "dense_vector", "dims": %d },
                     "label":         { "type": "keyword" },
                     "question":      { "type": "text" },
                     "label_version": { "type": "keyword" },
                     "model":         { "type": "keyword" }
                   }
                 }
               }
               """
                .formatted(dim);
    }

    private static List<Float> toList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float value : vector) {
            list.add(value);
        }
        return list;
    }

    @Override
    public void close() {
        try {
            transport.close();
        } catch (IOException e) {
            log.debug("[知识库][语义] 关闭意图索引客户端失败：{}", e.getMessage());
        }
    }
}
