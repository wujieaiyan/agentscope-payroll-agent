package io.agentscope.examples.payroll.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.service.EsMetrics;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 知识库分块索引：复用本机 ES，使用独立索引与 cjk_bigram 分词。 */
@Service
public class KbElasticsearchService {

    private static final Logger log = LoggerFactory.getLogger(KbElasticsearchService.class);
    private static final long AVAILABILITY_TTL_MS = 30_000;
    private static final Duration INDEX_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(15);
    private static final int BULK_SHARD_BYTES = 5 * 1024 * 1024;
    private static final int SEARCH_PAGE_SIZE = 1000;
    private static final int RECONCILE_AGG_PAGE_SIZE = 500;

    private final ObjectMapper objectMapper;
    private final KbEmbeddingService embeddingService;
    private final HttpClient http;
    private final String baseUrl;
    private final String index;
    private final String authHeader;
    private final boolean enabled;
    private final int dim;
    private final Duration searchTimeout;
    private final AtomicLong lastCheck = new AtomicLong(0);
    private volatile boolean available;
    private volatile boolean indexChecked;
    private final Object indexLock = new Object();

    public KbElasticsearchService(
            ObjectMapper objectMapper,
            KbEmbeddingService embeddingService,
            @Value("${payroll.kb.es-enabled:true}") boolean enabled,
            @Value("${payroll.kb.es-url:http://localhost:9200}") String esUrl,
            @Value("${payroll.kb.es-username:}") String username,
            @Value("${payroll.kb.es-password:}") String password,
            @Value("${payroll.kb.es-index:payroll-kb-chunks}") String index,
            @Value("${payroll.kb.embedding-dim:768}") int dim,
            @Value("${payroll.kb.search.timeout-ms:1500}") long searchTimeoutMs) {
        this.objectMapper = objectMapper;
        this.embeddingService = embeddingService;
        this.enabled = enabled;
        this.baseUrl = esUrl == null ? "http://localhost:9200" : esUrl.trim().replaceAll("/+$", "");
        this.index = index == null || index.isBlank() ? "payroll-kb-chunks" : index;
        this.dim = Math.max(64, dim);
        // 检索请求的读超时必须与单库预算同量级：超时线程会继续占住调用线程，扩池只是推迟问题。
        this.searchTimeout = Duration.ofMillis(Math.max(200L, searchTimeoutMs));
        this.authHeader =
                username == null || username.isBlank()
                        ? null
                        : "Basic "
                                + Base64.getEncoder()
                                        .encodeToString(
                                                (username + ":" + (password == null ? "" : password))
                                                        .getBytes(StandardCharsets.UTF_8));
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    public record SearchHit(long chunkId, double score, double vectorScore, double keywordScore) {}

    public record IndexResult(int written, int skipped) {}

    public boolean enabled() {
        return enabled;
    }

    public boolean available() {
        if (!enabled) {
            return false;
        }
        long now = System.currentTimeMillis();
        long checked = lastCheck.get();
        if (now - checked < AVAILABILITY_TTL_MS) {
            return available;
        }
        if (!lastCheck.compareAndSet(checked, now)) {
            return available;
        }
        try {
            Response response = request("GET", "/", null, Duration.ofSeconds(2));
            available = response.status() / 100 == 2;
        } catch (RuntimeException e) {
            available = false;
        }
        return available;
    }

    public void ensureIndex() {
        if (indexChecked) {
            return;
        }
        synchronized (indexLock) {
            if (indexChecked) {
                return;
            }
            Response head = request("HEAD", "/" + index, null, INDEX_TIMEOUT);
            if (head.status() == 404) {
                Response created = request("PUT", "/" + index, mapping(true), INDEX_TIMEOUT);
                if (created.status() / 100 != 2) {
                    log.warn(
                            "[知识库] 创建 ES 索引失败（将退回标准分词）：status={}，body={}",
                            created.status(),
                            preview(created.body()));
                    Response fallback = request("PUT", "/" + index, mapping(false), INDEX_TIMEOUT);
                    if (fallback.status() / 100 != 2) {
                        throw KbEsErrorClassifier.exception(
                                fallback.status(), extractErrorType(fallback.body()));
                    }
                }
            } else if (head.status() / 100 != 2) {
                throw KbEsErrorClassifier.exception(head.status(), extractErrorType(head.body()));
            }
            indexChecked = true;
        }
    }

    /**
     * 严格整文档写入：先删 ES 中不在新全集内的旧分块，再以 external version 写入新全集，并刷新索引。
     * 缺少有效向量的可检索分块、非 2xx、批量项失败与刷新失败都抛类型化异常。
     */
    public IndexResult indexDocumentStrict(
            long seriesId,
            long documentId,
            long revision,
            String documentName,
            String documentExt,
            List<Chunk> chunks) {
        if (!enabled) {
            return new IndexResult(0, 0);
        }
        if (revision <= 0) {
            throw new KbEsPermanentException("ES_INVALID_REVISION");
        }
        if (chunks == null || chunks.isEmpty()) {
            throw new KbEsPermanentException("ES_NO_INDEXABLE_CHUNKS");
        }
        ensureIndex();
        int skipped = 0;
        List<Map<String, Object>> sources = new ArrayList<>();
        Set<Long> newIds = new LinkedHashSet<>();
        for (Chunk chunk : chunks) {
            if (chunk.level() == ChunkLevel.PARENT) {
                skipped++;
                continue;
            }
            float[] vector = embeddingService.fromJson(chunk.vector());
            if (vector == null || vector.length != dim) {
                throw new KbEsPermanentException("ES_VECTOR_INVALID");
            }
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("chunkId", chunk.id());
            source.put("seriesId", seriesId);
            source.put("documentId", documentId);
            source.put("seq", chunk.seq());
            source.put("chunkLevel", chunk.level().name());
            source.put("content", chunk.content());
            source.put("titlePath", chunk.titlePath());
            source.put("pageNo", chunk.pageNo());
            source.put("status", chunk.status());
            source.put("documentName", documentName);
            source.put("documentExt", documentExt);
            source.put("vector", vector);
            sources.add(source);
            newIds.add(chunk.id());
        }
        if (sources.isEmpty()) {
            throw new KbEsPermanentException("ES_NO_INDEXABLE_CHUNKS");
        }
        Set<Long> existing = findDocumentChunkIdsStrict(seriesId, documentId);
        List<Long> staleIds = new ArrayList<>();
        for (Long existingId : existing) {
            if (!newIds.contains(existingId)) {
                staleIds.add(existingId);
            }
        }
        if (!staleIds.isEmpty()) {
            bulkDeleteStrict(staleIds, revision, false);
        }
        bulkIndexStrict(sources, revision);
        refreshIndexStrict();
        return new IndexResult(sources.size(), skipped);
    }

    /** 严格按 ID 删除文档分块（活系列禁止 delete_by_query）；ES 未启用才是成功空操作。 */
    public void deleteDocumentStrict(long seriesId, long documentId, long revision) {
        deleteDocumentStrict(seriesId, documentId, revision, List.of());
    }

    /** 同上，并合并 MySQL 现态中已知的分块 ID（ES 查询与 MySQL 现态取并集）。 */
    public void deleteDocumentStrict(
            long seriesId, long documentId, long revision, Collection<Long> knownChunkIds) {
        if (!enabled) {
            return;
        }
        if (revision <= 0) {
            throw new KbEsPermanentException("ES_INVALID_REVISION");
        }
        Set<Long> targets = new LinkedHashSet<>(findDocumentChunkIdsStrict(seriesId, documentId));
        if (knownChunkIds != null) {
            for (Long id : knownChunkIds) {
                if (id != null) {
                    targets.add(id);
                }
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        bulkDeleteStrict(new ArrayList<>(targets), revision, true);
    }

    /** 仅用于系列已删除/不存在的清理；失败必须抛类型化异常。 */
    public void deleteSeriesStrict(long seriesId) {
        if (!enabled) {
            return;
        }
        Map<String, Object> query = Map.of("query", Map.of("term", Map.of("seriesId", seriesId)));
        String body;
        try {
            body = objectMapper.writeValueAsString(query);
        } catch (IOException e) {
            throw new IllegalStateException("序列化 ES 删除请求失败：" + e.getMessage(), e);
        }
        Response response =
                request(
                        "POST",
                        "/" + index + "/_delete_by_query?refresh=true&conflicts=proceed",
                        body,
                        WRITE_TIMEOUT);
        if (response.status() == 404
                && "index_not_found_exception".equals(extractErrorType(response.body()))) {
            return;
        }
        if (response.status() / 100 != 2) {
            throw KbEsErrorClassifier.exception(response.status(), extractErrorType(response.body()));
        }
        try {
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode failures = root.path("failures");
            if (failures.isArray() && !failures.isEmpty()) {
                JsonNode first = failures.get(0);
                String type = first.path("cause").path("type").asText(null);
                if (type == null || type.isBlank()) {
                    type = first.path("reason").path("type").asText(null);
                }
                throw KbEsErrorClassifier.exception(500, type);
            }
        } catch (IOException e) {
            throw new KbEsTransientException("ES_INVALID_RESPONSE", false, e);
        }
    }

    /** 读取索引 UUID，用于识别索引被删除重建；索引不存在时按需创建。 */
    public String currentIndexUuid() {
        if (!enabled) {
            return null;
        }
        ensureIndex();
        Response response = request("GET", "/" + index, null, INDEX_TIMEOUT);
        if (response.status() / 100 != 2) {
            throw KbEsErrorClassifier.exception(response.status(), extractErrorType(response.body()));
        }
        try {
            String uuid = objectMapper.readTree(response.body()).path("uuid").asText("");
            if (uuid.isBlank()) {
                throw new KbEsTransientException("ES_UUID_MISSING", true);
            }
            return uuid;
        } catch (IOException e) {
            throw new KbEsTransientException("ES_INVALID_RESPONSE", false, e);
        }
    }

    /** 按 seriesId + documentId 查询 ES 现有分块 ID（SINGLE/CHILD）。 */
    public Set<Long> findDocumentChunkIdsStrict(long seriesId, long documentId) {
        Set<Long> ids = new LinkedHashSet<>();
        if (!enabled) {
            return ids;
        }
        Long last = null;
        while (true) {
            Map<String, Object> query = new LinkedHashMap<>();
            query.put("size", SEARCH_PAGE_SIZE);
            query.put("_source", List.of("chunkId"));
            query.put("sort", List.of(Map.of("chunkId", "asc")));
            if (last != null) {
                query.put("search_after", List.of(last));
            }
            query.put(
                    "query",
                    Map.of(
                            "bool",
                            Map.of(
                                    "filter",
                                    List.of(
                                            Map.of("term", Map.of("seriesId", seriesId)),
                                            Map.of("term", Map.of("documentId", documentId)),
                                            Map.of(
                                                    "terms",
                                                    Map.of(
                                                            "chunkLevel",
                                                            List.of("SINGLE", "CHILD")))))));
            String body;
            try {
                body = objectMapper.writeValueAsString(query);
            } catch (IOException e) {
                throw new IllegalStateException("序列化 ES 查询请求失败：" + e.getMessage(), e);
            }
            Response response =
                    request(
                            "POST",
                            "/" + index + "/_search",
                            body,
                            searchTimeout.compareTo(WRITE_TIMEOUT) > 0
                                    ? searchTimeout
                                    : WRITE_TIMEOUT);
            if (response.status() == 404
                    && "index_not_found_exception".equals(extractErrorType(response.body()))) {
                return ids;
            }
            if (response.status() / 100 != 2) {
                throw KbEsErrorClassifier.exception(
                        response.status(), extractErrorType(response.body()));
            }
            try {
                JsonNode hits = objectMapper.readTree(response.body()).path("hits").path("hits");
                for (JsonNode hit : hits) {
                    long chunkId = hit.path("_source").path("chunkId").asLong(0);
                    if (chunkId > 0) {
                        ids.add(chunkId);
                    }
                    JsonNode sort = hit.path("sort").path(0);
                    if (sort.isNumber()) {
                        last = sort.asLong();
                    }
                }
                if (hits.size() < SEARCH_PAGE_SIZE || last == null) {
                    return ids;
                }
            } catch (IOException e) {
                throw new KbEsTransientException("ES_INVALID_RESPONSE", false, e);
            }
        }
    }

    /**
     * 按系列聚合各文档在 ES 中的可检索分块数（SINGLE/CHILD），供对账比对；
     * 使用 composite 分页，避免一次拉取全部文档。
     */
    public Map<Long, Long> countDocumentChunksBySeries(long seriesId) {
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (!enabled) {
            return counts;
        }
        Map<String, Object> after = null;
        while (true) {
            Map<String, Object> composite = new LinkedHashMap<>();
            composite.put("size", RECONCILE_AGG_PAGE_SIZE);
            composite.put(
                    "sources",
                    List.of(Map.of("documentId", Map.of("terms", Map.of("field", "documentId")))));
            if (after != null) {
                composite.put("after", after);
            }
            Map<String, Object> query = new LinkedHashMap<>();
            query.put("size", 0);
            query.put(
                    "query",
                    Map.of(
                            "bool",
                            Map.of(
                                    "filter",
                                    List.of(
                                            Map.of("term", Map.of("seriesId", seriesId)),
                                            Map.of(
                                                    "terms",
                                                    Map.of(
                                                            "chunkLevel",
                                                            List.of("SINGLE", "CHILD")))))));
            query.put("aggs", Map.of("by_doc", Map.of("composite", composite)));
            String body;
            try {
                body = objectMapper.writeValueAsString(query);
            } catch (IOException e) {
                throw new IllegalStateException("序列化 ES 对账聚合请求失败：" + e.getMessage(), e);
            }
            Response response =
                    request("POST", "/" + index + "/_search", body, WRITE_TIMEOUT);
            if (response.status() == 404
                    && "index_not_found_exception".equals(extractErrorType(response.body()))) {
                return counts;
            }
            if (response.status() / 100 != 2) {
                throw KbEsErrorClassifier.exception(
                        response.status(), extractErrorType(response.body()));
            }
            try {
                JsonNode agg = objectMapper.readTree(response.body()).path("aggregations").path("by_doc");
                JsonNode buckets = agg.path("buckets");
                int size = 0;
                for (JsonNode bucket : buckets) {
                    long documentId = bucket.path("key").path("documentId").asLong(0);
                    long docCount = bucket.path("doc_count").asLong(0);
                    if (documentId > 0) {
                        counts.put(documentId, docCount);
                    }
                    size++;
                }
                JsonNode afterKey = agg.path("after_key");
                if (size < RECONCILE_AGG_PAGE_SIZE || !afterKey.isObject() || afterKey.isEmpty()) {
                    return counts;
                }
                Map<String, Object> next = new LinkedHashMap<>();
                JsonNode docKey = afterKey.path("documentId");
                if (!docKey.isNumber()) {
                    return counts;
                }
                next.put("documentId", docKey.asLong());
                after = next;
            } catch (IOException e) {
                throw new KbEsTransientException("ES_INVALID_RESPONSE", false, e);
            }
        }
    }

    private void bulkIndexStrict(List<Map<String, Object>> sources, long revision) {
        StringBuilder body = new StringBuilder();
        int pendingBytes = 0;
        for (Map<String, Object> source : sources) {
            String action =
                    "{\"index\":{\"_index\":\""
                            + index
                            + "\",\"_id\":\""
                            + source.get("chunkId")
                            + "\",\"version\":"
                            + revision
                            + ",\"version_type\":\"external\"}}\n";
            String document;
            try {
                document = objectMapper.writeValueAsString(source);
            } catch (IOException e) {
                throw new IllegalStateException("序列化索引文档失败：" + e.getMessage(), e);
            }
            int bytes =
                    action.getBytes(StandardCharsets.UTF_8).length
                            + document.getBytes(StandardCharsets.UTF_8).length
                            + 1;
            if (pendingBytes > 0 && pendingBytes + bytes > BULK_SHARD_BYTES) {
                postBulkStrict(body.toString(), false, revision);
                body.setLength(0);
                pendingBytes = 0;
            }
            body.append(action).append(document).append('\n');
            pendingBytes += bytes;
        }
        if (pendingBytes > 0) {
            postBulkStrict(body.toString(), false, revision);
        }
    }

    private void bulkDeleteStrict(List<Long> ids, long revision, boolean refresh) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        StringBuilder body = new StringBuilder();
        for (Long id : ids) {
            body.append(
                    "{\"delete\":{\"_index\":\""
                            + index
                            + "\",\"_id\":\""
                            + id
                            + "\",\"version\":"
                            + revision
                            + ",\"version_type\":\"external\"}}\n");
        }
        postBulkStrict(body.toString(), refresh, revision);
    }

    private void postBulkStrict(String body, boolean refresh, long revision) {
        Response response = request("POST", "/_bulk?refresh=" + refresh, body, WRITE_TIMEOUT);
        if (response.status() / 100 != 2) {
            throw KbEsErrorClassifier.exception(response.status(), extractErrorType(response.body()));
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(response.body());
        } catch (IOException e) {
            throw new KbEsTransientException("ES_INVALID_RESPONSE", false, e);
        }
        if (!root.path("errors").asBoolean(false)) {
            return;
        }
        for (JsonNode item : root.path("items")) {
            if (!item.isObject()) {
                continue;
            }
            var fields = item.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode result = entry.getValue();
                int status = result.path("status").asInt(0);
                if (status >= 200 && status < 300) {
                    continue;
                }
                if ("delete".equals(entry.getKey()) && status == 404) {
                    continue;
                }
                String errorType = result.path("error").path("type").asText(null);
                if (errorType == null && result.path("error").isTextual()) {
                    errorType = result.path("error").asText();
                }
                boolean conflict =
                        status == 409
                                || KbEsErrorClassifier.VERSION_CONFLICT.equals(
                                        KbEsErrorClassifier.normalize(errorType));
                if (conflict) {
                    long chunkId = parseId(result.path("_id").asText(null));
                    handleVersionConflict(chunkId, revision);
                    continue;
                }
                throw KbEsErrorClassifier.exception(status, errorType);
            }
        }
    }

    private long parseId(String idText) {
        if (idText != null && !idText.isBlank()) {
            try {
                return Long.parseLong(idText.trim());
            } catch (NumberFormatException ignored) {
                throw new KbEsTransientException("ES_INVALID_RESPONSE", false);
            }
        }
        throw new KbEsTransientException("ES_INVALID_RESPONSE", false);
    }

    private void handleVersionConflict(long chunkId, long revision) {
        Response response = request("GET", "/" + index + "/_doc/" + chunkId, null, INDEX_TIMEOUT);
        if (response.status() == 404) {
            return;
        }
        if (response.status() / 100 != 2) {
            throw KbEsErrorClassifier.exception(response.status(), extractErrorType(response.body()));
        }
        try {
            JsonNode root = objectMapper.readTree(response.body());
            long version = root.path("_version").asLong(0);
            if (version == revision) {
                return;
            }
            if (version > revision) {
                throw new KbEsStaleExecutionException(KbEsErrorClassifier.VERSION_CONFLICT);
            }
            throw new KbEsTransientException(KbEsErrorClassifier.VERSION_CONFLICT, false);
        } catch (IOException e) {
            throw new KbEsTransientException("ES_INVALID_RESPONSE", false, e);
        }
    }

    private void refreshIndexStrict() {
        Response response = request("POST", "/" + index + "/_refresh", null, WRITE_TIMEOUT);
        if (response.status() / 100 != 2) {
            throw KbEsErrorClassifier.exception(response.status(), extractErrorType(response.body()));
        }
    }

    public List<SearchHit> search(
            long seriesId,
            float[] vector,
            String queryText,
            int topK,
            boolean hybrid,
            double vectorWeight) {
        if (!available() || topK <= 0) {
            return List.of();
        }
        Map<Long, SearchHit> merged = new LinkedHashMap<>();
        int size = Math.max(topK, 10);
        if (vector != null && vector.length == dim) {
            List<SearchHit> vectorHits = searchVector(seriesId, vector, size);
            for (SearchHit hit : vectorHits) {
                merged.put(hit.chunkId(), hit);
            }
        }
        if (hybrid && queryText != null && !queryText.isBlank()) {
            List<SearchHit> keywordHits = keywordSearch(seriesId, queryText, size);
            double maxKeyword =
                    keywordHits.stream().mapToDouble(SearchHit::keywordScore).max().orElse(0);
            for (SearchHit keyword : keywordHits) {
                double normalized = maxKeyword > 0 ? keyword.keywordScore() / maxKeyword : 0;
                SearchHit existing = merged.get(keyword.chunkId());
                if (existing == null) {
                    merged.put(
                            keyword.chunkId(),
                            new SearchHit(keyword.chunkId(), normalized, 0, normalized));
                } else {
                    merged.put(
                            keyword.chunkId(),
                            new SearchHit(
                                    keyword.chunkId(),
                                    existing.vectorScore() * vectorWeight
                                            + normalized * (1 - vectorWeight),
                                    existing.vectorScore(),
                                    normalized));
                }
            }
        }
        if (merged.isEmpty()) {
            return List.of();
        }
        double weight = hybrid ? Math.max(0, Math.min(1, vectorWeight)) : 1.0;
        List<SearchHit> result = new ArrayList<>();
        for (SearchHit hit : merged.values()) {
            double keyword = hit.keywordScore();
            double score =
                    hit.vectorScore() > 0 || keyword == 0
                            ? hit.vectorScore() * weight + keyword * (1 - weight)
                            : keyword;
            result.add(
                    new SearchHit(
                            hit.chunkId(),
                            Math.max(0, Math.min(1, score)),
                            hit.vectorScore(),
                            keyword));
        }
        result.sort((a, b) -> Double.compare(b.score(), a.score()));
        return result.size() > topK ? result.subList(0, topK) : result;
    }

    private List<SearchHit> searchVector(long seriesId, float[] vector, int size) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("size", size);
        query.put(
                "query",
                Map.of(
                        "script_score",
                        Map.of(
                                "query",
                                Map.of(
                                        "bool",
                                        Map.of(
                                                "filter",
                                                List.of(
                                                        Map.of("term", Map.of("seriesId", seriesId)),
                                                        Map.of(
                                                                "terms",
                                                                Map.of(
                                                                        "chunkLevel",
                                                                        List.of("SINGLE", "CHILD")))))),
                                "script",
                                Map.of(
                                        "source",
                                        VECTOR_SCORE_SCRIPT,
                                        "params",
                                        Map.of("q", toList(vector))))));
        try {
            Response response =
                    request(
                            "POST",
                            "/" + index + "/_search",
                            objectMapper.writeValueAsString(query),
                            searchTimeout);
            if (response.status() / 100 != 2) {
                log.warn(
                        "[知识库] ES 向量检索失败：status={}，body={}",
                        response.status(),
                        preview(response.body()));
                return List.of();
            }
            List<SearchHit> hits = new ArrayList<>();
            for (JsonNode hit : objectMapper.readTree(response.body()).path("hits").path("hits")) {
                long chunkId = hit.path("_source").path("chunkId").asLong();
                double cosine = hit.path("_score").asDouble(0);
                double normalized = normalizedVectorScore(cosine);
                hits.add(new SearchHit(chunkId, normalized, normalized, 0));
            }
            return hits;
        } catch (IOException e) {
            log.warn("[知识库] ES 向量检索失败：{}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 关键词召回（multi_match：content^2 + titlePath），供融合 BM25 路由直接复用；
     * 返回的 {@link SearchHit#keywordScore()} 为 ES 原始相关度，调用方需自行归一化。
     */
    public List<SearchHit> keywordSearch(long seriesId, String queryText, int size) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("size", size);
        query.put(
                "query",
                Map.of(
                        "bool",
                        Map.of(
                                "filter",
                                List.of(
                                        Map.of("term", Map.of("seriesId", seriesId)),
                                        Map.of(
                                                "terms",
                                                Map.of(
                                                        "chunkLevel",
                                                        List.of("SINGLE", "CHILD")))),
                                "must",
                                List.of(
                                        Map.of(
                                                "multi_match",
                                                Map.of(
                                                        "query",
                                                        queryText,
                                                        "fields",
                                                        List.of("content^2", "titlePath"),
                                                        "type",
                                                        "best_fields"))))));
        try {
            Response response =
                    request(
                            "POST",
                            "/" + index + "/_search",
                            objectMapper.writeValueAsString(query),
                            searchTimeout);
            if (response.status() / 100 != 2) {
                return List.of();
            }
            List<SearchHit> hits = new ArrayList<>();
            for (JsonNode hit : objectMapper.readTree(response.body()).path("hits").path("hits")) {
                long chunkId = hit.path("_source").path("chunkId").asLong();
                double score = hit.path("_score").asDouble(0);
                hits.add(new SearchHit(chunkId, score, 0, score));
            }
            return hits;
        } catch (IOException e) {
            log.warn("[知识库] ES 关键词检索失败：{}", e.getMessage());
            return List.of();
        }
    }

    private String mapping(boolean cjk) {
        String analyzerPart =
                cjk
                        ? """
                          "settings": {
                            "analysis": {
                              "analyzer": {
                                "kb_text": {
                                  "type": "custom",
                                  "tokenizer": "standard",
                                  "filter": ["lowercase", "cjk_bigram"]
                                }
                              }
                            }
                          },
                          """
                        : "";
        String analyzer = cjk ? "kb_text" : "standard";
        return """
               {
                 %s
                 "mappings": {
                   "properties": {
                     "chunkId":      { "type": "long" },
                     "seriesId":     { "type": "long" },
                     "documentId":   { "type": "long" },
                     "seq":          { "type": "integer" },
                     "chunkLevel":   { "type": "keyword" },
                     "content":      { "type": "text", "analyzer": "%s" },
                     "titlePath":    { "type": "text", "analyzer": "%s" },
                     "pageNo":       { "type": "integer" },
                     "status":       { "type": "keyword" },
                     "documentName": { "type": "text" },
                     "documentExt":  { "type": "keyword" },
                     "vector":       { "type": "dense_vector", "dims": %d, "index": true }
                   }
                 }
               }
               """
                .formatted(analyzerPart, analyzer, analyzer, dim);
    }

    private String extractErrorType(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode error = root.path("error");
            if (error.isTextual()) {
                return error.asText();
            }
            if (error.isObject()) {
                JsonNode type = error.path("type");
                if (type.isTextual() && !type.asText().isBlank()) {
                    return type.asText();
                }
                JsonNode rootCause = error.path("root_cause").path(0).path("type");
                if (rootCause.isTextual() && !rootCause.asText().isBlank()) {
                    return rootCause.asText();
                }
            }
            JsonNode cause = root.path("failures").path(0).path("cause").path("type");
            if (cause.isTextual() && !cause.asText().isBlank()) {
                return cause.asText();
            }
        } catch (IOException ignored) {
            // 非 JSON 响应按状态码归类
        }
        return null;
    }

    protected Response request(String method, String path, String body, Duration timeout) {
        long startedAt = EsMetrics.start();
        try {
            HttpRequest.Builder builder =
                    HttpRequest.newBuilder(URI.create(baseUrl + path))
                            .timeout(timeout)
                            .header("Content-Type", "application/json");
            if (authHeader != null) {
                builder.header("Authorization", authHeader);
            }
            HttpRequest.BodyPublisher publisher =
                    body == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
            builder.method(method, publisher);
            try {
                HttpResponse<String> response =
                        http.send(
                                builder.build(),
                                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new Response(response.statusCode(), response.body());
            } catch (IOException e) {
                throw new KbEsTransientException("ES_IO_ERROR", true, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new KbEsTransientException("ES_INTERRUPTED", true, e);
            }
        } finally {
            EsMetrics.record(op(path), startedAt);
        }
    }

    /** 按请求路径归类 op：search / index / refresh / delete，其余按管理类请求计。 */
    private static String op(String path) {
        if (path == null) {
            return "admin";
        }
        if (path.contains("_search")) {
            return "search";
        }
        if (path.contains("_bulk") || path.contains("_doc")) {
            return "index";
        }
        if (path.contains("_refresh")) {
            return "refresh";
        }
        if (path.contains("_delete_by_query")) {
            return "delete";
        }
        return "admin";
    }

    protected record Response(int status, String body) {}

    private List<Float> toList(float[] vector) {
        List<Float> values = new ArrayList<>(vector.length);
        for (float value : vector) {
            values.add(value);
        }
        return values;
    }

    /**
     * 向量打分脚本。必须是原始余弦 [-1,1]，由 {@link #normalizedVectorScore(double)} 统一截断，
     * 与本地路径 {@code max(0, cosine)} 保持同一语义；不要改成 (1+cos)/2 之类的映射。
     */
    static final String VECTOR_SCORE_SCRIPT = "cosineSimilarity(params.q, 'vector')";

    /** 向量分统一为与本地路径一致的非负余弦：正交=0，方向一致=1。 */
    static double normalizedVectorScore(double cosine) {
        return Math.max(0, Math.min(1, cosine));
    }

    private static String preview(String text) {
        if (text == null) {
            return "";
        }
        String flattened = text.replaceAll("\\s+", " ").trim();
        return flattened.length() <= 300 ? flattened : flattened.substring(0, 300) + "…";
    }
}
