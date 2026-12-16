package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.kb.KbConfigModels.ConfigPayload;
import io.agentscope.examples.payroll.kb.KbConfigModels.RetrievalConfig;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalHit;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalResult;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalTestRequest;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.KbRole;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.kb.KbModels.ConfigVersion;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 绝对准入层：字面覆盖率不足时弃答，与排序、向量阈值解耦。 */
class KbRetrievalAdmissionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long SERIES_ID = 1L;

    @Test
    @DisplayName("字面相似但覆盖率 0.25 的块在默认 0.35 准入下被丢弃并弃答")
    void lowCoverageHitIsRejectedAtDefaultThreshold() {
        List<Chunk> chunks = List.of(chunk(1, 10, 1, "员工可申请补充医疗保险。", "第二章/福利"));

        RetrievalResult result =
                search(chunks, "年假怎么申请", new float[64], true, 0.35, 0.1);

        assertTrue(result.hits().isEmpty());
        Map<?, ?> admission = (Map<?, ?>) result.diagnostics().get("admission");
        assertEquals(Boolean.TRUE, admission.get("enabled"));
        assertEquals(1, admission.get("dropped"));
        assertEquals("LOW_RELEVANCE", admission.get("reason"));
        assertEquals(Boolean.TRUE, result.diagnostics().get("abstained"));
    }

    @Test
    @DisplayName("请求级阈值 0.2 时同一命中被保留，证明准入按覆盖率而非排序分")
    void requestThresholdOverrideAdmitsSameHit() {
        List<Chunk> chunks = List.of(chunk(1, 10, 1, "员工可申请补充医疗保险。", "第二章/福利"));

        RetrievalResult result =
                search(chunks, "年假怎么申请", new float[64], true, 0.2, 0.1);

        assertEquals(1, result.hits().size());
        RetrievalHit hit = result.hits().get(0);
        assertEquals(1, hit.chunkId());
        assertEquals(0.25, hit.relevance(), 1e-9);
        assertEquals(Boolean.FALSE, result.diagnostics().get("abstained"));
    }

    @Test
    @DisplayName("关闭准入时低覆盖命中照常返回，行为与整改前一致")
    void admissionOffKeepsLowCoverageHit() {
        List<Chunk> chunks = List.of(chunk(1, 10, 1, "员工可申请补充医疗保险。", "第二章/福利"));

        RetrievalResult result =
                search(chunks, "年假怎么申请", new float[64], false, 0.35, 0.1);

        assertEquals(1, result.hits().size());
        Map<?, ?> admission = (Map<?, ?>) result.diagnostics().get("admission");
        assertEquals(Boolean.FALSE, admission.get("enabled"));
        assertEquals(0, admission.get("dropped"));
    }

    @Test
    @DisplayName("向量阈值不作为准入门槛：BM25 命中即使向量分为 0 也按覆盖率放行")
    void bm25HitAdmittedWithoutVectorScore() {
        List<Chunk> chunks = List.of(chunk(2, 11, 1, "年假五天。", "第三章/休假"));

        RetrievalResult result =
                search(chunks, "年假五天", new float[64], true, 0.35, 0.99);

        assertEquals(1, result.hits().size());
        RetrievalHit hit = result.hits().get(0);
        assertEquals(0.0, hit.vectorScore(), 1e-9);
        assertEquals(1.0, hit.relevance(), 1e-9);
        assertFalse(hit.routes().contains("VECTOR"));
    }

    @Test
    @DisplayName("向量分达到准入阈值时，无字面重合的块也能命中（统一后的余弦口径）")
    void vectorOnlyHitAdmittedByUnifiedCosine() {
        float[] vector = vector(3);
        List<Chunk> chunks = List.of(chunk(3, 12, 1, "婚庆福利申请流程。", "第四章/福利", vectorJson(3)));

        RetrievalResult result = search(chunks, "年假", vector, true, 0.35, 0.1);

        assertEquals(1, result.hits().size());
        RetrievalHit hit = result.hits().get(0);
        assertTrue(hit.routes().contains("VECTOR"));
        assertEquals(1.0, hit.vectorScore(), 1e-9);
        assertTrue(hit.relevance() >= 0.35);
    }

    private static RetrievalResult search(
            List<Chunk> chunks,
            String query,
            float[] queryVector,
            boolean admissionEnabled,
            double admissionThreshold,
            double vectorThreshold) {
        KbEmbeddingService embeddings = embeddings(queryVector);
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
                        Map<Long, String> vectors = new HashMap<>();
                        for (Chunk chunk : chunks) {
                            if (ids.contains(chunk.id()) && chunk.vector() != null) {
                                vectors.put(chunk.id(), chunk.vector());
                            }
                        }
                        return vectors;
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
                        return List.of(document(10), document(11), document(12));
                    }
                };
        KbElasticsearchService elasticsearch =
                new KbElasticsearchService(
                        MAPPER, embeddings, false, "http://127.0.0.1:1", "", "", "test-kb", 64, 1500);
        KbRetrievalService service =
                new KbRetrievalService(
                        chunkStore,
                        documentStore,
                        configService(vectorThreshold),
                        permissions(),
                        embeddings,
                        elasticsearch,
                        new KbAnswerService(
                                MAPPER, false, "http://127.0.0.1:1", "test", Duration.ofSeconds(1)),
                        settings(admissionEnabled),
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
                        null);
        return service.search(
                SERIES_ID,
                new RetrievalTestRequest(query, 5, null, false, admissionThreshold, null),
                AuthUser.system());
    }

    private static KbConfigService configService(double vectorThreshold) {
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
                retrieval.similarityThreshold = vectorThreshold;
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

    private static KbRetrievalSettings settings(boolean admissionEnabled) {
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
                admissionEnabled);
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
        return chunk(id, documentId, seq, content, titlePath, null);
    }

    private static Chunk chunk(
            long id, long documentId, int seq, String content, String titlePath, String vector) {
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
                vector,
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

    private static float[] vector(int index) {
        float[] vector = new float[64];
        vector[index] = 1;
        return vector;
    }

    private static String vectorJson(int index) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < 64; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(i == index ? "1.0" : "0.0");
        }
        return builder.append(']').toString();
    }
}
