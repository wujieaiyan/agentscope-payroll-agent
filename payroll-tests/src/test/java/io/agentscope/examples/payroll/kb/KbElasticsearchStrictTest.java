package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.kb.KbElasticsearchService.IndexResult;
import io.agentscope.examples.payroll.kb.KbElasticsearchService.Response;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KbElasticsearchStrictTest {

    private static final String INDEX = "test-kb";
    private static final long SERIES_ID = 42L;
    private static final long DOCUMENT_ID = 7L;

    @Test
    @DisplayName("严格索引先删旧块再以 external version 写入全集并刷新")
    void indexDocumentStrictDeletesStaleAndIndexesWithExternalVersion() {
        FakeEs es =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            if ("POST".equals(call.method())
                                    && "/test-kb/_search".equals(call.path())) {
                                return new Response(
                                        200,
                                        "{\"hits\":{\"hits\":[{\"_source\":{\"chunkId\":500},\"sort\":[500]}]}}");
                            }
                            if (call.path().startsWith("/_bulk")) {
                                if (call.body().contains("\"delete\"")) {
                                    return new Response(
                                            200,
                                            "{\"errors\":false,\"items\":[{\"delete\":{\"status\":200,\"_id\":\"500\"}}]}");
                                }
                                return new Response(
                                        200,
                                        "{\"errors\":false,\"items\":[{\"index\":{\"status\":201,\"_id\":\"11\"}},{\"index\":{\"status\":201,\"_id\":\"12\"}}]}");
                            }
                            if ("POST".equals(call.method())
                                    && "/test-kb/_refresh".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            throw new AssertionError("unexpected ES call: " + call);
                        });
        List<Chunk> chunks =
                List.of(
                        chunk(8, ChunkLevel.PARENT, 0, "父块", null),
                        chunk(11, ChunkLevel.SINGLE, 1, "正文A", null),
                        chunk(12, ChunkLevel.CHILD, 2, "正文B", 8L));

        IndexResult result =
                es.indexDocumentStrict(SERIES_ID, DOCUMENT_ID, 9L, "制度.pdf", "pdf", chunks);

        assertEquals(2, result.written());
        assertEquals(1, result.skipped());
        List<Call> calls = es.calls;
        assertEquals(5, calls.size());
        assertTrue(calls.get(0).method().equals("HEAD") && calls.get(0).path().equals("/test-kb"));
        Call search = calls.get(1);
        assertEquals("/test-kb/_search", search.path());
        assertTrue(search.body().contains("\"seriesId\":42"), search.body());
        assertTrue(search.body().contains("\"documentId\":7"), search.body());
        assertTrue(search.body().contains("\"chunkLevel\":[\"SINGLE\",\"CHILD\"]"), search.body());

        Call deleteBulk = calls.get(2);
        assertTrue(deleteBulk.path().startsWith("/_bulk"), deleteBulk.path());
        assertTrue(
                deleteBulk
                        .body()
                        .contains(
                                "\"delete\":{\"_index\":\"test-kb\",\"_id\":\"500\",\"version\":9,\"version_type\":\"external\"}"),
                deleteBulk.body());

        Call indexBulk = calls.get(3);
        assertTrue(indexBulk.body().contains("\"index\":{"), indexBulk.body());
        assertTrue(
                indexBulk
                        .body()
                        .contains("\"_id\":\"11\",\"version\":9,\"version_type\":\"external\""),
                indexBulk.body());
        assertTrue(
                indexBulk
                        .body()
                        .contains("\"_id\":\"12\",\"version\":9,\"version_type\":\"external\""),
                indexBulk.body());
        assertTrue(indexBulk.body().contains("\"documentName\":\"制度.pdf\""), indexBulk.body());
        assertTrue(indexBulk.body().contains("\"seriesId\":42"), indexBulk.body());
        assertTrue(indexBulk.body().contains("\"documentId\":7"), indexBulk.body());

        Call refresh = calls.get(4);
        assertEquals("POST", refresh.method());
        assertEquals("/test-kb/_refresh", refresh.path());
    }

    @Test
    @DisplayName("严格索引校验 revision、分块非空与向量合法性，ES 关闭时为空操作")
    void indexDocumentStrictValidatesInputs() {
        FakeEs es = new FakeEs(true, call -> new Response(200, "{}"));
        KbEsPermanentException invalidRevision =
                assertThrows(
                        KbEsPermanentException.class,
                        () ->
                                es.indexDocumentStrict(
                                        SERIES_ID,
                                        DOCUMENT_ID,
                                        0L,
                                        "a.pdf",
                                        "pdf",
                                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null))));
        assertEquals("ES_INVALID_REVISION", invalidRevision.code());
        assertTrue(es.calls.isEmpty());

        KbEsPermanentException empty =
                assertThrows(
                        KbEsPermanentException.class,
                        () ->
                                es.indexDocumentStrict(
                                        SERIES_ID, DOCUMENT_ID, 1L, "a.pdf", "pdf", List.of()));
        assertEquals("ES_NO_INDEXABLE_CHUNKS", empty.code());

        KbEsPermanentException onlyParent =
                assertThrows(
                        KbEsPermanentException.class,
                        () ->
                                es.indexDocumentStrict(
                                        SERIES_ID,
                                        DOCUMENT_ID,
                                        1L,
                                        "a.pdf",
                                        "pdf",
                                        List.of(chunk(8, ChunkLevel.PARENT, 0, "父块", null))));
        assertEquals("ES_NO_INDEXABLE_CHUNKS", onlyParent.code());

        KbEmbeddingService badEmbedding = mock(KbEmbeddingService.class);
        when(badEmbedding.fromJson(anyString())).thenReturn(new float[10]);
        FakeEs badVector =
                new FakeEs(true, badEmbedding, call -> new Response(200, "{}"));
        KbEsPermanentException invalidVector =
                assertThrows(
                        KbEsPermanentException.class,
                        () ->
                                badVector.indexDocumentStrict(
                                        SERIES_ID,
                                        DOCUMENT_ID,
                                        1L,
                                        "a.pdf",
                                        "pdf",
                                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null))));
        assertEquals("ES_VECTOR_INVALID", invalidVector.code());

        FakeEs disabled =
                new FakeEs(
                        false,
                        call -> {
                            throw new AssertionError("disabled ES must not send requests");
                        });
        IndexResult emptyResult =
                disabled.indexDocumentStrict(
                        SERIES_ID,
                        DOCUMENT_ID,
                        1L,
                        "a.pdf",
                        "pdf",
                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null)));
        assertEquals(0, emptyResult.written());
        disabled.deleteDocumentStrict(SERIES_ID, DOCUMENT_ID, 1L, List.of(11L));
        disabled.deleteSeriesStrict(SERIES_ID);
        assertNull(disabled.currentIndexUuid());
        assertTrue(disabled.findDocumentChunkIdsStrict(SERIES_ID, DOCUMENT_ID).isEmpty());
        assertTrue(disabled.countDocumentChunksBySeries(SERIES_ID).isEmpty());
        assertTrue(disabled.calls.isEmpty());
    }

    @Test
    @DisplayName("批量项版本冲突时按 ES 当前版本区分过期/可重试/一致")
    void versionConflictIsResolvedByCurrentVersion() {
        FakeEs stale =
                conflictEs(
                        "{\"errors\":true,\"items\":[{\"index\":{\"status\":409,\"_id\":\"11\",\"error\":{\"type\":\"version_conflict_engine_exception\"}}}]}",
                        "{\"_version\":12}");
        KbEsStaleExecutionException staleError =
                assertThrows(
                        KbEsStaleExecutionException.class,
                        () ->
                                stale.indexDocumentStrict(
                                        SERIES_ID,
                                        DOCUMENT_ID,
                                        9L,
                                        "a.pdf",
                                        "pdf",
                                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null))));
        assertEquals("version_conflict_engine_exception", staleError.code());

        FakeEs lower =
                conflictEs(
                        "{\"errors\":true,\"items\":[{\"index\":{\"status\":409,\"_id\":\"11\",\"error\":{\"type\":\"version_conflict_engine_exception\"}}}]}",
                        "{\"_version\":3}");
        KbEsTransientException lowerError =
                assertThrows(
                        KbEsTransientException.class,
                        () ->
                                lower.indexDocumentStrict(
                                        SERIES_ID,
                                        DOCUMENT_ID,
                                        9L,
                                        "a.pdf",
                                        "pdf",
                                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null))));
        assertFalse(lowerError.global());

        FakeEs equal =
                conflictEs(
                        "{\"errors\":true,\"items\":[{\"index\":{\"status\":409,\"_id\":\"11\",\"error\":{\"type\":\"version_conflict_engine_exception\"}}}]}",
                        "{\"_version\":9}");
        IndexResult result =
                equal.indexDocumentStrict(
                        SERIES_ID,
                        DOCUMENT_ID,
                        9L,
                        "a.pdf",
                        "pdf",
                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null)));
        assertEquals(1, result.written());
        assertTrue(equal.calls.stream().anyMatch(call -> call.path().equals("/test-kb/_refresh")));
    }

    private static FakeEs conflictEs(String bulkBody, String docBody) {
        return new FakeEs(
                true,
                call -> {
                    if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                        return new Response(200, "{}");
                    }
                    if ("POST".equals(call.method())
                            && "/test-kb/_search".equals(call.path())) {
                        return new Response(200, "{\"hits\":{\"hits\":[]}}");
                    }
                    if (call.path().startsWith("/_bulk")) {
                        return new Response(200, bulkBody);
                    }
                    if ("GET".equals(call.method())
                            && "/test-kb/_doc/11".equals(call.path())) {
                        return new Response(200, docBody);
                    }
                    if ("POST".equals(call.method())
                            && "/test-kb/_refresh".equals(call.path())) {
                        return new Response(200, "{}");
                    }
                    throw new AssertionError("unexpected ES call: " + call);
                });
    }

    @Test
    @DisplayName("批量请求错误按类型抛出对应瞬时/永久异常")
    void bulkErrorsMapToTypedExceptions() {
        FakeEs unavailable =
                bulkFailingEs(503, "{\"error\":{\"type\":\"cluster_block_exception\"}}");
        KbEsTransientException global =
                assertThrows(
                        KbEsTransientException.class,
                        () ->
                                unavailable.indexDocumentStrict(
                                        SERIES_ID,
                                        DOCUMENT_ID,
                                        1L,
                                        "a.pdf",
                                        "pdf",
                                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null))));
        assertTrue(global.global());
        assertEquals("cluster_block_exception", global.code());

        FakeEs permanent =
                bulkFailingEs(400, "{\"error\":{\"type\":\"mapper_parsing_exception\"}}");
        KbEsPermanentException permanentError =
                assertThrows(
                        KbEsPermanentException.class,
                        () ->
                                permanent.indexDocumentStrict(
                                        SERIES_ID,
                                        DOCUMENT_ID,
                                        1L,
                                        "a.pdf",
                                        "pdf",
                                        List.of(chunk(11, ChunkLevel.SINGLE, 0, "正文", null))));
        assertEquals("mapper_parsing_exception", permanentError.code());
    }

    private static FakeEs bulkFailingEs(int status, String body) {
        return new FakeEs(
                true,
                call -> {
                    if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                        return new Response(200, "{}");
                    }
                    if ("POST".equals(call.method())
                            && "/test-kb/_search".equals(call.path())) {
                        return new Response(200, "{\"hits\":{\"hits\":[]}}");
                    }
                    if (call.path().startsWith("/_bulk")) {
                        return new Response(status, body);
                    }
                    throw new AssertionError("unexpected ES call: " + call);
                });
    }

    @Test
    @DisplayName("严格删除按 ES 现有 ID 与 MySQL 已知 ID 并集删除")
    void deleteDocumentStrictMergesKnownIds() {
        FakeEs es =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            if ("POST".equals(call.method())
                                    && "/test-kb/_search".equals(call.path())) {
                                return new Response(
                                        200,
                                        "{\"hits\":{\"hits\":[{\"_source\":{\"chunkId\":100},\"sort\":[100]}]}}");
                            }
                            if (call.path().startsWith("/_bulk")) {
                                return new Response(200, "{\"errors\":false,\"items\":[]}");
                            }
                            throw new AssertionError("unexpected ES call: " + call);
                        });

        es.deleteDocumentStrict(SERIES_ID, DOCUMENT_ID, 5L, List.of(200L, 100L));

        List<Call> bulkCalls =
                es.calls.stream().filter(call -> call.path().startsWith("/_bulk")).toList();
        assertEquals(1, bulkCalls.size());
        String body = bulkCalls.get(0).body();
        assertEquals(2, countOccurrences(body, "\"delete\":{"), body);
        assertTrue(body.contains("\"_id\":\"100\""), body);
        assertTrue(body.contains("\"_id\":\"200\""), body);
        assertTrue(body.contains("\"version\":5"), body);
        assertTrue(body.contains("\"version_type\":\"external\""), body);
        assertTrue(bulkCalls.get(0).path().contains("refresh=true"), bulkCalls.get(0).path());

        FakeEs empty =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            if ("POST".equals(call.method())
                                    && "/test-kb/_search".equals(call.path())) {
                                return new Response(200, "{\"hits\":{\"hits\":[]}}");
                            }
                            throw new AssertionError("unexpected ES call: " + call);
                        });
        empty.deleteDocumentStrict(SERIES_ID, DOCUMENT_ID, 5L, List.of());
        assertTrue(
                empty.calls.stream().noneMatch(call -> call.path().startsWith("/_bulk")));
    }

    @Test
    @DisplayName("系列级删除只在索引不存在时静默成功，其余失败抛类型化异常")
    void deleteSeriesStrictHandlesMissingIndexAndFailures() {
        FakeEs missing =
                new FakeEs(
                        true,
                        call ->
                                new Response(
                                        404,
                                        "{\"error\":{\"type\":\"index_not_found_exception\"}}"));
        missing.deleteSeriesStrict(SERIES_ID);
        assertEquals(1, missing.calls.size());
        assertTrue(
                missing.calls.get(0).path().startsWith("/test-kb/_delete_by_query"),
                missing.calls.get(0).path());
        assertTrue(missing.calls.get(0).path().contains("refresh=true"));
        assertTrue(missing.calls.get(0).path().contains("conflicts=proceed"));
        assertTrue(missing.calls.get(0).body().contains("\"seriesId\":42"));

        FakeEs partialFailure =
                new FakeEs(
                        true,
                        call ->
                                new Response(
                                        200,
                                        "{\"failures\":[{\"cause\":{\"type\":\"cluster_block_exception\"}}]}"));
        KbEsTransientException failure =
                assertThrows(
                        KbEsTransientException.class, () -> partialFailure.deleteSeriesStrict(SERIES_ID));
        assertTrue(failure.global());
        assertEquals("cluster_block_exception", failure.code());

        FakeEs error =
                new FakeEs(
                        true,
                        call ->
                                new Response(
                                        400,
                                        "{\"error\":{\"type\":\"illegal_argument_exception\"}}"));
        KbEsPermanentException permanent =
                assertThrows(
                        KbEsPermanentException.class, () -> error.deleteSeriesStrict(SERIES_ID));
        assertEquals("illegal_argument_exception", permanent.code());
    }

    @Test
    @DisplayName("索引 UUID 读取缺失或失败时抛出类型化异常")
    void currentIndexUuidReadsUuidAndClassifiesErrors() {
        FakeEs ok =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            if ("GET".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{\"uuid\":\"abc-123\"}");
                            }
                            throw new AssertionError("unexpected ES call: " + call);
                        });
        assertEquals("abc-123", ok.currentIndexUuid());

        FakeEs missingUuid =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            return new Response(200, "{}");
                        });
        KbEsTransientException missing =
                assertThrows(KbEsTransientException.class, missingUuid::currentIndexUuid);
        assertEquals("ES_UUID_MISSING", missing.code());
        assertTrue(missing.global());

        FakeEs unavailable =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            return new Response(
                                    503, "{\"error\":{\"type\":\"unavailable_shards_exception\"}}");
                        });
        KbEsTransientException error =
                assertThrows(KbEsTransientException.class, unavailable::currentIndexUuid);
        assertTrue(error.global());
        assertEquals("unavailable_shards_exception", error.code());
    }

    @Test
    @DisplayName("严格查询按 search_after 翻页，索引缺失返回空集合")
    void findDocumentChunkIdsStrictPaginates() {
        String firstPage = hitsJson(1, 1000);
        String secondPage = hitsJson(1001, 1001);
        FakeEs es =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            if ("POST".equals(call.method())
                                    && "/test-kb/_search".equals(call.path())) {
                                if (call.body().contains("\"search_after\"")) {
                                    return new Response(200, secondPage);
                                }
                                return new Response(200, firstPage);
                            }
                            throw new AssertionError("unexpected ES call: " + call);
                        });

        Set<Long> ids = es.findDocumentChunkIdsStrict(SERIES_ID, DOCUMENT_ID);

        assertEquals(1001, ids.size());
        assertTrue(ids.contains(1L));
        assertTrue(ids.contains(1001L));
        List<Call> searches =
                es.calls.stream()
                        .filter(call -> call.path().equals("/test-kb/_search"))
                        .toList();
        assertEquals(2, searches.size());
        assertFalse(searches.get(0).body().contains("\"search_after\""));
        assertTrue(searches.get(1).body().contains("\"search_after\":[1000]"), searches.get(1).body());

        FakeEs missingIndex =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            return new Response(
                                    404,
                                    "{\"error\":{\"type\":\"index_not_found_exception\"}}");
                        });
        assertTrue(missingIndex.findDocumentChunkIdsStrict(SERIES_ID, DOCUMENT_ID).isEmpty());
    }

    @Test
    @DisplayName("对账聚合按 composite after_key 翻页解析每个文档的分块计数")
    void countDocumentChunksBySeriesParsesAndPaginates() {
        String firstPage = aggJson(1, 500, true);
        String secondPage = aggJson(501, 501, false);
        FakeEs es =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            if ("POST".equals(call.method())
                                    && "/test-kb/_search".equals(call.path())) {
                                assertTrue(call.body().contains("\"aggs\""), call.body());
                                if (call.body().contains("\"after\"")) {
                                    return new Response(200, secondPage);
                                }
                                return new Response(200, firstPage);
                            }
                            throw new AssertionError("unexpected ES call: " + call);
                        });

        Map<Long, Long> counts = es.countDocumentChunksBySeries(SERIES_ID);

        assertEquals(501, counts.size());
        assertEquals(2L, counts.get(1L));
        assertEquals(2L, counts.get(501L));
        List<Call> searches =
                es.calls.stream()
                        .filter(call -> call.path().equals("/test-kb/_search"))
                        .toList();
        assertEquals(2, searches.size());
        assertTrue(
                searches.get(1).body().contains("\"after\":{\"documentId\":500}"),
                searches.get(1).body());

        FakeEs small =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            return new Response(
                                    200,
                                    "{\"aggregations\":{\"by_doc\":{\"buckets\":[{\"key\":{\"documentId\":10},\"doc_count\":3},{\"key\":{\"documentId\":11},\"doc_count\":2}]}}}");
                        });
        Map<Long, Long> single = small.countDocumentChunksBySeries(SERIES_ID);
        assertEquals(Map.of(10L, 3L, 11L, 2L), single);

        FakeEs missingIndex =
                new FakeEs(
                        true,
                        call -> {
                            if ("HEAD".equals(call.method()) && "/test-kb".equals(call.path())) {
                                return new Response(200, "{}");
                            }
                            return new Response(
                                    404,
                                    "{\"error\":{\"type\":\"index_not_found_exception\"}}");
                        });
        assertTrue(missingIndex.countDocumentChunksBySeries(SERIES_ID).isEmpty());
    }

    private static String hitsJson(int startId, int endId) {
        StringBuilder builder = new StringBuilder("{\"hits\":{\"hits\":[");
        boolean first = true;
        for (int id = startId; id <= endId; id++) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append("{\"_source\":{\"chunkId\":")
                    .append(id)
                    .append("},\"sort\":[")
                    .append(id)
                    .append("]}");
        }
        builder.append("]}}");
        return builder.toString();
    }

    private static String aggJson(int startId, int endId, boolean withAfterKey) {
        StringBuilder builder = new StringBuilder("{\"aggregations\":{\"by_doc\":{\"buckets\":[");
        boolean first = true;
        for (int id = startId; id <= endId; id++) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append("{\"key\":{\"documentId\":")
                    .append(id)
                    .append("},\"doc_count\":2}");
        }
        builder.append("]");
        if (withAfterKey) {
            builder.append(",\"after_key\":{\"documentId\":").append(endId).append("}");
        }
        builder.append("}}}");
        return builder.toString();
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(token, index)) >= 0) {
            count++;
            index += token.length();
        }
        return count;
    }

    private static Chunk chunk(long id, ChunkLevel level, int seq, String content, Long parentId) {
        return new Chunk(
                id,
                SERIES_ID,
                DOCUMENT_ID,
                parentId,
                level,
                seq,
                content,
                "hash-" + id,
                content.length(),
                0,
                content.length(),
                1,
                null,
                "标题",
                "{}",
                "[]",
                "TEST",
                "ACTIVE",
                Instant.now());
    }

    private static KbEmbeddingService embedding() {
        KbEmbeddingService embedding = mock(KbEmbeddingService.class);
        when(embedding.fromJson(anyString())).thenReturn(new float[64]);
        return embedding;
    }

    private record Call(String method, String path, String body) {}

    private static final class FakeEs extends KbElasticsearchService {

        private final List<Call> calls = new ArrayList<>();
        private final Function<Call, Response> handler;

        FakeEs(boolean enabled, Function<Call, Response> handler) {
            this(enabled, embedding(), handler);
        }

        FakeEs(boolean enabled, KbEmbeddingService embedding, Function<Call, Response> handler) {
            super(
                    new ObjectMapper(),
                    embedding,
                    enabled,
                    "http://127.0.0.1:1",
                    "",
                    "",
                    INDEX,
                    64,
                    1500);
            this.handler = handler;
        }

        @Override
        protected Response request(String method, String path, String body, Duration timeout) {
            Call call = new Call(method, path, body);
            calls.add(call);
            return handler.apply(call);
        }
    }
}
