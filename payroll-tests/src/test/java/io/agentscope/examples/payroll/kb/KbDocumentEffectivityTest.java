package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.kb.KbConfigModels.ConfigPayload;
import io.agentscope.examples.payroll.kb.KbConfigModels.RetrievalConfig;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalHit;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalResult;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalTestRequest;
import io.agentscope.examples.payroll.kb.KbDtos.UpdateEffectivityRequest;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbEnums.DocStatus;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.KbRole;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import io.agentscope.examples.payroll.kb.KbModels.ConfigVersion;
import io.agentscope.examples.payroll.kb.KbModels.Document;
import io.agentscope.examples.payroll.service.AuditService;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** 文档时效区间、内容版本与乐观锁：检索侧过滤、引用版本号、并发冲突 409。 */
@Tag("integration")
class KbDocumentEffectivityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long SERIES_ID = 1L;

    @Test
    @DisplayName("时效区间含两端：生效当天与失效当天仍有效，越界失效")
    void effectiveIntervalIsInclusive() {
        Document document = document(1, LocalDate.parse("2026-01-01"), LocalDate.parse("2026-12-31"));
        assertFalse(KbRetrievalService.effective(document, LocalDate.parse("2025-12-31")));
        assertTrue(KbRetrievalService.effective(document, LocalDate.parse("2026-01-01")));
        assertTrue(KbRetrievalService.effective(document, LocalDate.parse("2026-12-31")));
        assertFalse(KbRetrievalService.effective(document, LocalDate.parse("2027-01-01")));

        Document openEnded = document(2, null, null);
        assertTrue(KbRetrievalService.effective(openEnded, LocalDate.parse("2030-01-01")));
    }

    @Test
    @DisplayName("时效字段落库并递增 row_version，旧版本号更新返回 false")
    void effectivityRoundTripAndOptimisticLock() {
        PayrollDatabase database = MySqlTestDatabase.openDatabase("kb-effectivity-" + System.nanoTime());
        KbDocumentStore store = PayrollMappers.forDatabase(database).kbDocumentStore();
        Document inserted = store.insert(draft());
        assertEquals(1L, inserted.contentVersion());
        assertNull(inserted.effectiveFrom());
        assertNull(inserted.versionLabel());

        assertTrue(
                store.updateEffectivity(
                        inserted.id(),
                        LocalDate.parse("2026-01-01"),
                        LocalDate.parse("2026-12-31"),
                        "2026版",
                        inserted.rowVersion()));
        Document updated = store.findById(inserted.id()).orElseThrow();
        assertEquals(LocalDate.parse("2026-01-01"), updated.effectiveFrom());
        assertEquals(LocalDate.parse("2026-12-31"), updated.effectiveTo());
        assertEquals("2026版", updated.versionLabel());
        assertEquals(inserted.rowVersion() + 1, updated.rowVersion());

        assertFalse(
                store.updateEffectivity(
                        inserted.id(), null, null, null, inserted.rowVersion()),
                "过期 row_version 必须更新失败");
        assertEquals(
                "2026版", store.findById(inserted.id()).orElseThrow().versionLabel());

        store.updateResult(inserted.id(), 3, 1024L, 12, null, 2L);
        assertEquals(2L, store.findById(inserted.id()).orElseThrow().contentVersion());
    }

    @Test
    @DisplayName("服务层按 row_version 更新时效，冲突抛 PayrollConflictException")
    void serviceThrowsConflictOnStaleRowVersion() {
        PayrollDatabase database = MySqlTestDatabase.openDatabase("kb-effectivity-svc-" + System.nanoTime());
        KbDocumentStore store = PayrollMappers.forDatabase(database).kbDocumentStore();
        Document inserted = store.insert(draft());
        KbDocumentService service = service(store, database);

        LocalDate from = LocalDate.parse("2026-01-01");
        LocalDate to = LocalDate.parse("2026-12-31");
        var view =
                service.updateEffectivity(
                        SERIES_ID,
                        inserted.id(),
                        new UpdateEffectivityRequest(from, to, "2026版", inserted.rowVersion()),
                        AuthUser.system());
        assertEquals("2026版", view.versionLabel());
        assertEquals(from, view.effectiveFrom());
        assertEquals(to, view.effectiveTo());

        assertThrows(
                PayrollConflictException.class,
                () ->
                        service.updateEffectivity(
                                SERIES_ID,
                                inserted.id(),
                                new UpdateEffectivityRequest(from, to, "2025版", inserted.rowVersion()),
                                AuthUser.system()));
        assertThrows(
                PayrollException.class,
                () ->
                        service.updateEffectivity(
                                SERIES_ID,
                                inserted.id(),
                                new UpdateEffectivityRequest(to, from, null, null),
                                AuthUser.system()));
    }

    @Test
    @DisplayName("检索按时点丢弃失效文档，引用携带内容版本与版本标签")
    void retrievalFiltersExpiredDocumentsAndReportsVersion() {
        List<Document> documents =
                List.of(
                        document(
                                1,
                                LocalDate.parse("2026-01-01"),
                                null,
                                "2026版",
                                2L,
                                "一线城市住宿费每晚上限五百元。"),
                        document(
                                2,
                                null,
                                LocalDate.parse("2025-12-31"),
                                "2025版",
                                1L,
                                "一线城市住宿费每晚上限四百元。"));

        RetrievalResult current = search(documents, LocalDate.parse("2026-12-01"));
        assertEquals(1, current.hits().size());
        RetrievalHit hit = current.hits().get(0);
        assertEquals(1, hit.documentId());
        assertEquals(2L, hit.documentVersion());
        assertEquals("2026版", hit.versionLabel());
        assertTrue(hit.content().contains("五百元"));

        RetrievalResult past = search(documents, LocalDate.parse("2025-06-01"));
        assertEquals(1, past.hits().size());
        assertEquals(2, past.hits().get(0).documentId());
        assertEquals("2025版", past.hits().get(0).versionLabel());
    }

    private static RetrievalResult search(List<Document> documents, LocalDate asOf) {
        List<Chunk> chunks =
                documents.stream()
                        .map(
                                document ->
                                        chunk(
                                                document.id() * 100,
                                                document.id(),
                                                document.id() == 1
                                                        ? "一线城市住宿费每晚上限五百元。"
                                                        : "一线城市住宿费每晚上限四百元。"))
                        .toList();
        KbEmbeddingService embeddings = zeroEmbeddings();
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
                        return documents;
                    }
                };
        KbRetrievalService service =
                new KbRetrievalService(
                        chunkStore,
                        documentStore,
                        configService(),
                        permissions(),
                        embeddings,
                        new KbElasticsearchService(
                                MAPPER,
                                embeddings,
                                false,
                                "http://127.0.0.1:1",
                                "",
                                "",
                                "test-kb",
                                64,
                                1500),
                        new KbAnswerService(
                                MAPPER, false, "http://127.0.0.1:1", "test", Duration.ofSeconds(1)),
                        new KbRetrievalSettings(
                                true,
                                "VECTOR,BM25,TITLE_PATH",
                                60,
                                1.0,
                                0.8,
                                0.5,
                                0.1,
                                0.1,
                                10,
                                3,
                                2000,
                                "local",
                                false),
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
                new RetrievalTestRequest("一线城市住宿费每晚上限", 5, null, false, null, asOf),
                AuthUser.system());
    }

    private static KbDocumentService service(KbDocumentStore store, PayrollDatabase database) {
        return new KbDocumentService(
                store,
                null,
                new KbDirectoryStore(null) {
                    @Override
                    public List<KbModels.Directory> findBySeries(long seriesId) {
                        return List.of();
                    }
                },
                new KbTagStore(null) {
                    @Override
                    public Map<Long, List<KbModels.Tag>> findByDocuments(Collection<Long> documentIds) {
                        return Map.of();
                    }
                },
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                permissions(),
                null,
                new AuditService(PayrollMappers.forDatabase(database).auditStore(), 30),
                1024 * 1024,
                10);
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
                retrieval.similarityThreshold = 0.0;
                retrieval.admissionEnabled = false;
                ConfigPayload payload = new ConfigPayload();
                payload.parse = KbConfigModels.defaultParse();
                payload.chunk = KbConfigModels.defaultChunk();
                payload.retrieval = retrieval;
                return payload;
            }
        };
    }

    private static KbPermissionService permissions() {
        return new KbPermissionService(null, null) {
            @Override
            public KbRole requireRead(long seriesId, AuthUser user) {
                return KbRole.READER;
            }

            @Override
            public KbRole requireMaintain(long seriesId, AuthUser user) {
                return KbRole.EDITOR;
            }
        };
    }

    private static KbEmbeddingService zeroEmbeddings() {
        float[] zero = new float[64];
        return new KbEmbeddingService(MAPPER, "http://127.0.0.1:1", "test", 64, 800) {
            @Override
            public Embedding embed(List<String> texts) {
                return new Embedding(List.of(zero), "HASH", false);
            }

            @Override
            public Embedding embedQuery(String text) {
                return new Embedding(List.of(zero), "HASH", false);
            }

            @Override
            public float[] fromJson(String json) {
                return null;
            }
        };
    }

    private static Document draft() {
        Instant now = Instant.now();
        return new Document(
                0L,
                SERIES_ID,
                0L,
                "员工手册.md",
                "md",
                "text/markdown",
                1024L,
                "sha-1",
                "kb/1",
                3,
                1024L,
                DocStatus.READY,
                null,
                null,
                0,
                null,
                0L,
                1L,
                now,
                now,
                null);
    }

    private static Document document(long id, LocalDate from, LocalDate to) {
        return document(id, from, to, null, 1L);
    }

    private static Document document(
            long id, LocalDate from, LocalDate to, String versionLabel, long contentVersion) {
        return document(id, from, to, versionLabel, contentVersion, null);
    }

    private static Document document(
            long id,
            LocalDate from,
            LocalDate to,
            String versionLabel,
            long contentVersion,
            String ignored) {
        Instant now = Instant.now();
        return new Document(
                id,
                SERIES_ID,
                0L,
                "差旅报销管理办法.md",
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
                10,
                null,
                1L,
                1L,
                now,
                now,
                null,
                from,
                to,
                versionLabel,
                contentVersion);
    }

    private static Chunk chunk(long id, long documentId, String content) {
        return new Chunk(
                id,
                SERIES_ID,
                documentId,
                null,
                ChunkLevel.SINGLE,
                1,
                content,
                null,
                content.length(),
                null,
                null,
                1,
                null,
                "第二章/住宿标准",
                null,
                null,
                "HASH",
                "ACTIVE",
                Instant.now());
    }
}
