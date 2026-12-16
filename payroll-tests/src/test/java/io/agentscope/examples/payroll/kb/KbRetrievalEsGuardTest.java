package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.kb.KbConfigModels.ConfigPayload;
import io.agentscope.examples.payroll.kb.KbConfigModels.RetrievalConfig;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalResult;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalTestRequest;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.KbRole;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.kb.KbModels.ConfigVersion;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 检索护栏（规格 §5.6）：ES 不可用或同步未清空时跳过 ES 并本地兜底，记录降级原因与指标。 */
class KbRetrievalEsGuardTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long SERIES_ID = 1L;
    private static final SimpleMeterRegistry METER_REGISTRY = new SimpleMeterRegistry();

    @BeforeAll
    static void registerMeterRegistry() {
        Metrics.globalRegistry.add(METER_REGISTRY);
    }

    @AfterAll
    static void removeMeterRegistry() {
        Metrics.globalRegistry.remove(METER_REGISTRY);
    }

    @Test
    @DisplayName("ES 未启用时标记 ES_DISABLED、本地命中仍返回并计数")
    void esDisabledSkipsEsAndKeepsLocalHits() {
        KbElasticsearchService es = mockEs(false, false);
        KbEsSyncService sync = mock(KbEsSyncService.class);

        long before = fallbackCount("ES_DISABLED");
        Result result = search(es, sync);
        long after = fallbackCount("ES_DISABLED");

        assertEquals("ES_DISABLED", result.result.diagnostics().get("es_skipped_reason"));
        assertEquals(1, result.result.hits().size());
        assertEquals("LOCAL", result.result.diagnostics().get("engine"));
        assertEquals(before + 1, after);
        verify(es, never())
                .search(
                        anyLong(),
                        org.mockito.ArgumentMatchers.any(),
                        anyString(),
                        org.mockito.ArgumentMatchers.anyInt(),
                        org.mockito.ArgumentMatchers.anyBoolean(),
                        org.mockito.ArgumentMatchers.anyDouble());
        verify(sync, never()).hasUnsynced(anyLong());
    }

    @Test
    @DisplayName("ES 已启用但不可用时标记 ES_UNAVAILABLE 并计数")
    void esUnavailableSkipsEsAndKeepsLocalHits() {
        KbElasticsearchService es = mockEs(true, false);
        KbEsSyncService sync = mock(KbEsSyncService.class);

        long before = fallbackCount("ES_UNAVAILABLE");
        Result result = search(es, sync);
        long after = fallbackCount("ES_UNAVAILABLE");

        assertEquals("ES_UNAVAILABLE", result.result.diagnostics().get("es_skipped_reason"));
        assertEquals(1, result.result.hits().size());
        assertEquals(before + 1, after);
        verify(sync, never()).hasUnsynced(anyLong());
    }

    @Test
    @DisplayName("该库存在未同步行时标记 ES_SYNC_PENDING 并计数")
    void unsyncedRowsBlockEs() {
        KbElasticsearchService es = mockEs(true, true);
        KbEsSyncService sync = mock(KbEsSyncService.class);
        when(sync.hasUnsynced(SERIES_ID)).thenReturn(true);

        long before = fallbackCount("ES_SYNC_PENDING");
        Result result = search(es, sync);
        long after = fallbackCount("ES_SYNC_PENDING");

        assertEquals("ES_SYNC_PENDING", result.result.diagnostics().get("es_skipped_reason"));
        assertEquals(1, result.result.hits().size());
        assertEquals("LOCAL", result.result.diagnostics().get("engine"));
        assertEquals(before + 1, after);
        verify(sync).hasUnsynced(SERIES_ID);
    }

    @Test
    @DisplayName("ES 启用、可用且无未同步行时不写降级原因也不计降级指标")
    void usableEsHasNoSkippedReason() {
        KbElasticsearchService es = mockEs(true, true);
        KbEsSyncService sync = mock(KbEsSyncService.class);
        when(sync.hasUnsynced(SERIES_ID)).thenReturn(false);

        long disabledBefore = fallbackCount("ES_DISABLED");
        long unavailableBefore = fallbackCount("ES_UNAVAILABLE");
        long pendingBefore = fallbackCount("ES_SYNC_PENDING");
        Result result = search(es, sync);

        assertNull(result.result.diagnostics().get("es_skipped_reason"));
        assertFalse(result.result.diagnostics().containsKey("es_skipped_reason"));
        assertEquals(Boolean.TRUE, result.result.diagnostics().get("esAvailable"));
        assertEquals(1, result.result.hits().size());
        assertEquals(disabledBefore, fallbackCount("ES_DISABLED"));
        assertEquals(unavailableBefore, fallbackCount("ES_UNAVAILABLE"));
        assertEquals(pendingBefore, fallbackCount("ES_SYNC_PENDING"));
        verify(sync).hasUnsynced(SERIES_ID);
    }

    private record Result(RetrievalResult result, KbElasticsearchService es) {}

    private static Result search(KbElasticsearchService es, KbEsSyncService sync) {
        float[] queryVector = new float[64];
        queryVector[0] = 1f;
        KbEmbeddingService embeddings = embeddings(queryVector);
        List<Chunk> chunks =
                List.of(chunk(2, 11, 1, "年假五天。", "第三章/休假"));
        KbChunkStore chunkStore =
                new KbChunkStore(null) {
                    @Override
                    public List<Chunk> findActiveBySeries(long seriesId) {
                        return chunks;
                    }

                    @Override
                    public List<Chunk> findActiveMetaBySeries(long seriesId, int limit) {
                        return chunks.stream().limit(limit).toList();
                    }

                    @Override
                    public List<Chunk> findActiveKeysBySeries(long seriesId, int limit) {
                        return chunks.stream().limit(limit).toList();
                    }

                    @Override
                    public Map<Long, String> findContentByIds(Collection<Long> ids) {
                        Map<Long, String> contents = new HashMap<>();
                        for (Chunk chunk : chunks) {
                            if (ids.contains(chunk.id())) {
                                contents.put(chunk.id(), chunk.content());
                            }
                        }
                        return contents;
                    }

                    @Override
                    public Map<Long, String> findVectorsByIds(Collection<Long> ids) {
                        return Map.of();
                    }

                    @Override
                    public List<Chunk> findByIds(Collection<Long> ids) {
                        return chunks.stream().filter(chunk -> ids.contains(chunk.id())).toList();
                    }
                };
        KbDocumentStore documentStore =
                new KbDocumentStore(null) {
                    @Override
                    public List<Document> findReadyBySeries(long seriesId) {
                        return List.of(document(11));
                    }
                };
        KbRetrievalService service =
                new KbRetrievalService(
                        chunkStore,
                        documentStore,
                        configService(),
                        permissions(),
                        embeddings,
                        es,
                        new KbAnswerService(
                                MAPPER, false, "http://127.0.0.1:1", "test", Duration.ofSeconds(1)),
                        settings(),
                        new KbRerankService(
                                new KbRerankSettings(
                                        "heuristic",
                                        "http://127.0.0.1:1",
                                        "local-hash-rerank",
                                        500,
                                        200,
                                        1200,
                                        20,
                                        3,
                                        30),
                                MAPPER),
                        sync);
        RetrievalResult result =
                service.search(
                        SERIES_ID,
                        new RetrievalTestRequest("年假五天", 5, null, false, null, null),
                        AuthUser.system());
        return new Result(result, es);
    }

    private static KbElasticsearchService mockEs(boolean enabled, boolean available) {
        KbElasticsearchService es = mock(KbElasticsearchService.class);
        when(es.enabled()).thenReturn(enabled);
        when(es.available()).thenReturn(available);
        return es;
    }

    private static long fallbackCount(String reason) {
        Counter counter =
                METER_REGISTRY
                        .find("payroll.kb.es.retrieval.fallback")
                        .tag("reason", reason)
                        .counter();
        return counter == null ? 0L : (long) counter.count();
    }

    private static KbConfigService configService() {
        return new KbConfigService(null, null, null, null, MAPPER) {
            @Override
            public ConfigVersion requireActiveConfig(long seriesId) {
                return new ConfigVersion(
                        1, seriesId, 1, IndexStrategy.HYBRID, "{}", "{}", "{}", null, 0,
                        Instant.now());
            }

            @Override
            public ConfigPayload payload(ConfigVersion version) {
                RetrievalConfig retrieval = KbConfigModels.defaultRetrieval();
                retrieval.rerankEnabled = false;
                retrieval.recallTopK = 20;
                retrieval.rerankTopN = 5;
                retrieval.similarityThreshold = 0.1;
                retrieval.admissionEnabled = true;
                retrieval.admissionThreshold = 0.35;
                ConfigPayload payload = new ConfigPayload();
                payload.parse = KbConfigModels.defaultParse();
                payload.chunk = KbConfigModels.defaultChunk();
                payload.retrieval = retrieval;
                return payload;
            }
        };
    }

    private static KbRetrievalSettings settings() {
        return new KbRetrievalSettings(
                true,
                "VECTOR,BM25,TITLE_PATH",
                60,
                1.0,
                0.8,
                0.5,
                0.1,
                0.1,
                3,
                3,
                2000,
                "local",
                true);
    }

    private static KbPermissionService permissions() {
        return new KbPermissionService(null, null) {
            @Override
            public KbRole requireRead(long seriesId, AuthUser user) {
                return KbRole.READER;
            }
        };
    }

    private static KbEmbeddingService embeddings(float[] queryVector) {
        return new KbEmbeddingService(MAPPER, "http://127.0.0.1:1", "test", 64, 800) {
            @Override
            public Embedding embed(List<String> texts) {
                return new Embedding(List.of(queryVector), "HASH", false);
            }

            @Override
            public Embedding embedQuery(String text) {
                return new Embedding(List.of(queryVector), "HASH", false);
            }

            @Override
            public float[] fromJson(String json) {
                if (json == null || json.isBlank()) {
                    return null;
                }
                try {
                    return MAPPER.readValue(json, float[].class);
                } catch (Exception e) {
                    return null;
                }
            }
        };
    }

    private static Chunk chunk(long id, long documentId, int seq, String content, String titlePath) {
        return new Chunk(
                id,
                SERIES_ID,
                documentId,
                null,
                ChunkLevel.SINGLE,
                seq,
                content,
                null,
                content.length(),
                null,
                null,
                1,
                null,
                titlePath,
                null,
                null,
                "HASH",
                "ACTIVE",
                Instant.now());
    }

    private static Document document(long id) {
        Instant now = Instant.now();
        return new Document(
                id,
                SERIES_ID,
                0L,
                "员工手册.md",
                "md",
                "text/markdown",
                1024L,
                "sha-" + id,
                "kb/" + id,
                3,
                1024L,
                DocStatus.READY,
                null,
                null,
                1,
                null,
                1L,
                1L,
                now,
                now,
                null);
    }
}
