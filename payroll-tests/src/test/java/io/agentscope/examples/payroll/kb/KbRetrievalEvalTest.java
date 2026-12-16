package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 检索金标评测：固定语料 + 固定用例，锁定 Recall@5 / Hit@5 / MRR@5 / 弃答准确率 / 失效版本泄漏。
 * 语料与用例见 {@code src/test/resources/kb-eval/kb-eval-cases.json}。
 */
class KbRetrievalEvalTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long SERIES_ID = 1L;
    private static final double ADMISSION_THRESHOLD = 0.35;
    private static final int TOP_K = 5;
    private static final double MIN_RECALL_AT_5 = 0.85;
    private static final double MIN_HIT_AT_5 = 0.95;
    private static final double MIN_MRR_AT_5 = 0.70;
    private static final double MIN_ABSTAIN_ACCURACY = 0.85;

    private static Eval cached;

    @Test
    @DisplayName("金标语料覆盖 14 文档、80 用例且分类齐全")
    void caseSetMatchesSpec() throws IOException {
        JsonNode corpus = corpus();
        assertEquals(14, corpus.path("documents").size());
        assertEquals(80, corpus.path("cases").size());
        Map<String, Integer> byCategory = new LinkedHashMap<>();
        for (JsonNode node : corpus.path("cases")) {
            byCategory.merge(node.path("category").asText(), 1, Integer::sum);
        }
        for (String category : List.of("expense", "leave", "comp", "hr", "it")) {
            assertEquals(10, byCategory.getOrDefault(category, 0), category + " 用例数");
        }
        assertEquals(20, byCategory.getOrDefault("no_answer", 0));
        assertEquals(10, byCategory.getOrDefault("stale_version", 0));
    }

    @Test
    @DisplayName("准入开启下 Recall@5/Hit@5/MRR@5 与弃答准确率满足门槛")
    void metricsMeetFloors() {
        Eval eval = eval();
        System.out.print(eval.report());
        assertTrue(
                eval.recallAt5() >= MIN_RECALL_AT_5,
                "Recall@5=" + eval.recallAt5() + " 低于 " + MIN_RECALL_AT_5 + "\n" + eval.failures());
        assertTrue(
                eval.hitAt5() >= MIN_HIT_AT_5,
                "Hit@5=" + eval.hitAt5() + " 低于 " + MIN_HIT_AT_5 + "\n" + eval.failures());
        assertTrue(
                eval.mrrAt5() >= MIN_MRR_AT_5,
                "MRR@5=" + eval.mrrAt5() + " 低于 " + MIN_MRR_AT_5 + "\n" + eval.failures());
        assertTrue(
                eval.abstainAccuracy() >= MIN_ABSTAIN_ACCURACY,
                "弃答准确率=" + eval.abstainAccuracy() + " 低于 " + MIN_ABSTAIN_ACCURACY
                        + "\n" + eval.failures());
    }

    @Test
    @DisplayName("被 2026 版取代的 2025 版文档在任何用例中都不泄漏")
    void staleVersionNeverLeaks() {
        Eval eval = eval();
        assertEquals(0, eval.staleLeaks().size(), "泄漏用例：" + eval.staleLeaks());
        for (CaseResult result : eval.results()) {
            if (!"stale_version".equals(result.category())) {
                continue;
            }
            for (RetrievalHit hit : result.hits()) {
                assertTrue(
                        hit.documentId() != 2 && hit.documentId() != 8,
                        result.id() + " 命中了失效版本文档 " + hit.documentId());
            }
        }
    }

    @Test
    @DisplayName("无答案问题在默认 0.35 准入下弃答")
    void noAnswerAbstains() {
        List<String> leaked = new ArrayList<>();
        for (CaseResult result : eval().results()) {
            if ("no_answer".equals(result.category()) && !result.hits().isEmpty()) {
                leaked.add(
                        result.id()
                                + " ["
                                + result.query()
                                + "] -> "
                                + result.hits().stream().map(RetrievalHit::chunkId).toList());
            }
        }
        assertTrue(leaked.isEmpty(), "无答案问题仍有命中：" + leaked);
    }

    private static Eval eval() {
        if (cached != null) {
            return cached;
        }
        JsonNode corpus;
        try {
            corpus = corpus();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        LocalDate asOf = LocalDate.parse(corpus.path("asOf").asText());
        List<Chunk> chunks = chunks(corpus);
        List<Document> documents = documents(corpus);
        KbRetrievalService service = service(chunks, documents);

        List<CaseResult> results = new ArrayList<>();
        for (JsonNode node : corpus.path("cases")) {
            String id = node.path("id").asText();
            String category = node.path("category").asText();
            String query = node.path("query").asText();
            Set<Long> expected = new LinkedHashSet<>();
            for (JsonNode chunkId : node.path("expect").path("chunkIds")) {
                expected.add(chunkId.asLong());
            }
            boolean expectAbstain = node.path("expect").path("abstain").asBoolean();
            RetrievalResult result =
                    service.search(
                            SERIES_ID,
                            new RetrievalTestRequest(query, TOP_K, null, false, null, asOf),
                            AuthUser.system());
            results.add(
                    new CaseResult(id, category, query, expected, expectAbstain, result.hits()));
        }
        cached = Eval.of(results);
        return cached;
    }

    private static JsonNode corpus() throws IOException {
        try (InputStream stream =
                KbRetrievalEvalTest.class.getResourceAsStream("/kb-eval/kb-eval-cases.json")) {
            if (stream == null) {
                throw new IOException("缺少 /kb-eval/kb-eval-cases.json");
            }
            return MAPPER.readTree(stream);
        }
    }

    private static List<Chunk> chunks(JsonNode corpus) {
        List<Chunk> chunks = new ArrayList<>();
        for (JsonNode node : corpus.path("chunks")) {
            chunks.add(
                    new Chunk(
                            node.path("id").asLong(),
                            SERIES_ID,
                            node.path("documentId").asLong(),
                            null,
                            ChunkLevel.SINGLE,
                            node.path("seq").asInt(),
                            node.path("content").asText(),
                            null,
                            node.path("content").asText().length(),
                            null,
                            null,
                            node.path("pageNo").isNull() ? null : node.path("pageNo").asInt(),
                            null,
                            node.path("titlePath").asText(""),
                            null,
                            null,
                            "HASH",
                            "ACTIVE",
                            Instant.now()));
        }
        return chunks;
    }

    private static List<Document> documents(JsonNode corpus) {
        List<Document> documents = new ArrayList<>();
        for (JsonNode node : corpus.path("documents")) {
            Instant now = Instant.now();
            documents.add(
                    new Document(
                            node.path("id").asLong(),
                            SERIES_ID,
                            0L,
                            node.path("name").asText(),
                            "txt",
                            "text/plain",
                            1024L,
                            "sha-" + node.path("id").asLong(),
                            "kb/" + node.path("id").asLong(),
                            3,
                            1024L,
                            DocStatus.READY,
                            null,
                            null,
                            10,
                            1L,
                            1L,
                            1L,
                            now,
                            now,
                            null,
                            localDate(node.path("effectiveFrom")),
                            localDate(node.path("effectiveTo")),
                            node.path("versionLabel").isNull()
                                    ? null
                                    : node.path("versionLabel").asText(),
                            node.path("contentVersion").asLong(1)));
        }
        return documents;
    }

    private static LocalDate localDate(JsonNode node) {
        return node == null || node.isNull() || node.asText().isBlank()
                ? null
                : LocalDate.parse(node.asText());
    }

    private static KbRetrievalService service(List<Chunk> chunks, List<Document> documents) {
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
        KbElasticsearchService elasticsearch =
                new KbElasticsearchService(
                        MAPPER, embeddings, false, "http://127.0.0.1:1", "", "", "test-kb", 64, 1500);
        KbAnswerService answers =
                new KbAnswerService(
                        MAPPER, false, "http://127.0.0.1:1", "test", Duration.ofSeconds(1));
        return new KbRetrievalService(
                chunkStore,
                documentStore,
                configService(),
                permissions(),
                embeddings,
                elasticsearch,
                answers,
                settings(),
                new KbRerankService(rerankSettings(), MAPPER),
                null);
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
                retrieval.rerankTopN = TOP_K;
                retrieval.similarityThreshold = 0.0;
                retrieval.admissionEnabled = true;
                retrieval.admissionThreshold = ADMISSION_THRESHOLD;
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
                10,
                3,
                2000,
                "local",
                true);
    }

    private static KbRerankSettings rerankSettings() {
        return new KbRerankSettings(
                "heuristic", "http://127.0.0.1:1", "local-hash-rerank", 500, 200, 1200, 20, 3, 30);
    }

    private static KbPermissionService permissions() {
        return new KbPermissionService(null, null) {
            @Override
            public KbRole requireRead(long seriesId, AuthUser user) {
                return KbRole.READER;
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

    private record CaseResult(
            String id,
            String category,
            String query,
            Set<Long> expected,
            boolean expectAbstain,
            List<RetrievalHit> hits) {

        List<Long> hitIds() {
            return hits.stream().map(RetrievalHit::chunkId).toList();
        }

        double recallAt(int k) {
            if (expected.isEmpty()) {
                return 1.0;
            }
            long matched =
                    hits.stream().limit(k).filter(hit -> expected.contains(hit.chunkId())).count();
            return (double) matched / expected.size();
        }

        boolean hitAt(int k) {
            return hits.stream().limit(k).anyMatch(hit -> expected.contains(hit.chunkId()));
        }

        double reciprocalRankAt(int k) {
            List<RetrievalHit> window = hits.stream().limit(k).toList();
            for (int i = 0; i < window.size(); i++) {
                if (expected.contains(window.get(i).chunkId())) {
                    return 1.0 / (i + 1);
                }
            }
            return 0.0;
        }

        boolean abstained() {
            return hits.isEmpty();
        }

        boolean staleLeak() {
            return hits.stream().anyMatch(hit -> hit.documentId() == 2 || hit.documentId() == 8);
        }
    }

    private record Eval(
            List<CaseResult> results,
            double recallAt5,
            double hitAt5,
            double mrrAt5,
            double abstainAccuracy,
            List<String> staleLeaks,
            List<String> failures) {

        static Eval of(List<CaseResult> results) {
            List<CaseResult> answerable =
                    results.stream().filter(result -> !result.expectAbstain()).toList();
            List<CaseResult> noAnswer =
                    results.stream().filter(CaseResult::expectAbstain).toList();
            double recall =
                    answerable.stream().mapToDouble(result -> result.recallAt(TOP_K)).average()
                            .orElse(0);
            double hit =
                    answerable.stream().filter(result -> result.hitAt(TOP_K)).count()
                            / (double) Math.max(1, answerable.size());
            double mrr =
                    answerable.stream()
                            .mapToDouble(result -> result.reciprocalRankAt(TOP_K))
                            .average()
                            .orElse(0);
            double abstain =
                    noAnswer.stream().filter(CaseResult::abstained).count()
                            / (double) Math.max(1, noAnswer.size());
            List<String> leaks =
                    results.stream()
                            .filter(CaseResult::staleLeak)
                            .map(result -> result.id() + " [" + result.query() + "]")
                            .toList();
            List<String> failures = new ArrayList<>();
            for (CaseResult result : results) {
                if (result.expectAbstain()) {
                    if (!result.abstained()) {
                        failures.add(
                                result.id()
                                        + " 期望弃答，实际命中 "
                                        + result.hitIds());
                    }
                } else if (!result.hitAt(TOP_K)) {
                    failures.add(
                            result.id()
                                    + " ["
                                    + result.query()
                                    + "] 期望 "
                                    + result.expected()
                                    + "，实际 "
                                    + result.hitIds());
                }
            }
            return new Eval(results, recall, hit, mrr, abstain, leaks, failures);
        }

        String report() {
            Map<String, int[]> perCategory = new LinkedHashMap<>();
            for (CaseResult result : results) {
                int[] counts = perCategory.computeIfAbsent(result.category(), key -> new int[2]);
                counts[0]++;
                if (result.expectAbstain() ? result.abstained() : result.hitAt(TOP_K)) {
                    counts[1]++;
                }
            }
            StringBuilder builder = new StringBuilder("\n[KB 检索评测]\n");
            perCategory.forEach(
                    (category, counts) ->
                            builder.append(
                                    String.format(
                                            "  %-14s %2d/%2d%n", category, counts[1], counts[0])));
            builder.append(
                    String.format(
                            "  Recall@5=%.3f Hit@5=%.3f MRR@5=%.3f AbstainAcc=%.3f StaleLeak=%d%n",
                            recallAt5, hitAt5, mrrAt5, abstainAccuracy, staleLeaks.size()));
            failures.forEach(failure -> builder.append("  ! ").append(failure).append('\n'));
            return builder.toString();
        }
    }
}
