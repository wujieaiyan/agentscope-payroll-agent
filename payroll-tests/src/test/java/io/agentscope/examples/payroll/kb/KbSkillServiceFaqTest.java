package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.examples.payroll.agent.KbQueryTools;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.SeriesStatus;
import io.agentscope.examples.payroll.kb.KbFaqService.MatchOutcome;
import io.agentscope.examples.payroll.kb.KbModels.Faq;
import io.agentscope.examples.payroll.kb.KbModels.Series;
import io.agentscope.examples.payroll.support.Permissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** `kb_search` 的 FAQ 接入（规格 §4.1/§4.3/§4.4）：off/shadow/on、输入来源、异常回落与权限。 */
class KbSkillServiceFaqTest {

    private static final long SERIES_ID = 1L;
    private static final long FAQ_ID = 9L;

    private KbSeriesService seriesService;
    private KbPermissionService permissionService;
    private KbRetrievalService retrievalService;
    private KbEmbeddingService embeddingService;
    private KbFaqService faqService;
    private AuthUser user;
    private Series series;
    private Faq faq;
    private KbFaqService.MatchOutcome exactOutcome;

    @BeforeEach
    void setUp() {
        seriesService = mock(KbSeriesService.class);
        permissionService = mock(KbPermissionService.class);
        retrievalService = mock(KbRetrievalService.class);
        embeddingService = mock(KbEmbeddingService.class);
        faqService = mock(KbFaqService.class);
        user =
                new AuthUser(
                        5L,
                        "tester",
                        "测试员",
                        "USER",
                        "普通用户",
                        null,
                        null,
                        Set.of(Permissions.KB_READ));
        series =
                new Series(
                        SERIES_ID,
                        "人事制度",
                        "",
                        1L,
                        7L,
                        IndexStrategy.HYBRID,
                        SeriesStatus.ACTIVE,
                        null,
                        0,
                        0,
                        0,
                        0L,
                        1L,
                        null,
                        null,
                        null);
        faq =
                new Faq(
                        FAQ_ID,
                        SERIES_ID,
                        "年假如何申请？",
                        "员工年假按工龄计算。",
                        "ACTIVE",
                        null,
                        null,
                        1L,
                        7L,
                        7L,
                        null,
                        null);
        exactOutcome =
                new MatchOutcome(
                        "exact", FAQ_ID, SERIES_ID, "EXACT", "QUESTION", 1.0, faq);
        when(seriesService.getAll(anyCollection(), eq(user)))
                .thenReturn(Map.of(SERIES_ID, series));
        when(embeddingService.embedQuery(anyString()))
                .thenReturn(new KbEmbeddingService.Embedding(List.of(), "HASH", false));
        when(retrievalService.search(
                        eq(SERIES_ID), any(), eq(user), any()))
                .thenReturn(
                        new KbDtos.RetrievalResult(
                                "年假如何申请？",
                                "KEYWORD",
                                1L,
                                List.of(),
                                null,
                                false,
                                Map.of("engine", "KEYWORD")));
    }

    @Test
    @DisplayName("mode=off 不查 FAQ、不追加诊断，检索链路与响应结构不变")
    void offModeSkipsFaqAndKeepsResponseShape() {
        KbSkillService service = service(settings("off"), faqService);
        Map<String, Object> data =
                invoke(service, Map.of("query", "年假如何申请？", "series_ids", List.of(SERIES_ID)));

        verifyNoInteractions(faqService);
        verify(embeddingService).embedQuery("年假如何申请？");
        verify(retrievalService).search(eq(SERIES_ID), any(), eq(user), any());
        assertFalse(data.containsKey("faq_matched"));
        assertFalse(data.containsKey("match_source"));
        Map<?, ?> diagnostics = (Map<?, ?>) data.get("diagnostics");
        assertFalse(diagnostics.containsKey("match_source"));
        assertFalse(diagnostics.containsKey("result"));
    }

    @Test
    @DisplayName("shadow 命中仍走 RAG，只在 data/diagnostics 追加匹配观测")
    void shadowHitKeepsRagAndAddsDiagnostics() {
        when(faqService.matchWithMetrics(any(), eq("年假如何申请？"), eq("ORIGINAL")))
                .thenReturn(exactOutcome);
        KbSkillService service = service(settings("shadow"), faqService);
        Map<String, Object> data =
                invoke(
                        service,
                        Map.of(
                                "query", "年假怎么申请",
                                "original_query", "  年假如何申请？ ",
                                "series_ids", List.of(SERIES_ID)));

        assertEquals(Boolean.FALSE, data.get("faq_matched"));
        assertEquals("ORIGINAL", data.get("match_source"));
        Map<?, ?> diagnostics = (Map<?, ?>) data.get("diagnostics");
        assertEquals("ORIGINAL", diagnostics.get("match_source"));
        assertEquals("exact", diagnostics.get("result"));
        verify(embeddingService).embedQuery("年假怎么申请");
        verify(retrievalService).search(eq(SERIES_ID), any(), eq(user), any());
    }

    @Test
    @DisplayName("on 精确命中直出 FAQ 响应且不调用嵌入/检索")
    void onExactHitReturnsFaqResponseWithoutEmbeddingOrRetrieval() {
        when(faqService.matchWithMetrics(any(), eq("年假如何申请？"), eq("ORIGINAL")))
                .thenReturn(exactOutcome);
        KbSkillService service = service(settings("on"), faqService);
        Map<String, Object> data =
                invoke(
                        service,
                        Map.of(
                                "query", "年假怎么申请",
                                "original_query", "年假如何申请？",
                                "series_ids", List.of(SERIES_ID)));

        assertEquals(Boolean.TRUE, data.get("faq_matched"));
        assertEquals("ORIGINAL", data.get("match_source"));
        assertEquals(Boolean.FALSE, data.get("truncated"));
        assertEquals(Boolean.FALSE, data.get("degraded"));
        assertEquals(List.of(), data.get("denied_series"));
        List<?> results = (List<?>) data.get("results");
        assertEquals(1, results.size());
        Map<?, ?> library = (Map<?, ?>) results.get(0);
        assertEquals(SERIES_ID, library.get("series_id"));
        assertEquals("人事制度", library.get("series_name"));
        List<?> hits = (List<?>) library.get("hits");
        assertEquals(1, hits.size());
        Map<?, ?> hit = (Map<?, ?>) hits.get(0);
        assertEquals(0, hit.get("chunk_id"));
        assertEquals(0, hit.get("document_id"));
        assertEquals(FAQ_ID, hit.get("faq_id"));
        assertEquals("FAQ", hit.get("source_type"));
        assertEquals("年假如何申请？", hit.get("question"));
        assertEquals("常见问题", hit.get("document_name"));
        assertEquals("年假如何申请？", hit.get("title_path"));
        assertEquals("员工年假按工龄计算。", hit.get("content"));
        assertEquals(1.0, ((Number) hit.get("score")).doubleValue(), 0.0001);
        assertEquals(1.0, ((Number) hit.get("relevance")).doubleValue(), 0.0001);
        assertEquals(List.of("FAQ_EXACT"), hit.get("routes"));
        assertEquals("K1", hit.get("point_id"));
        Map<?, ?> diagnostics = (Map<?, ?>) data.get("diagnostics");
        assertEquals("FAQ", diagnostics.get("engine"));
        assertEquals("EXACT", diagnostics.get("match_type"));
        assertEquals("ORIGINAL", diagnostics.get("match_source"));
        assertEquals(FAQ_ID, diagnostics.get("faq_id"));
        assertEquals(1.0, ((Number) diagnostics.get("score")).doubleValue(), 0.0001);
        assertNotNull(diagnostics.get("took_ms"));

        verify(faqService).matchWithMetrics(any(), eq("年假如何申请？"), eq("ORIGINAL"));
        verify(embeddingService, never()).embedQuery(anyString());
        verify(retrievalService, never()).search(anyLong(), any(), any(), any());
    }

    @Test
    @DisplayName("on 模糊命中路由为 FAQ_FUZZY；缺少 original_query 时用 query 并标记 QUERY_FALLBACK")
    void onFuzzyHitAndQueryFallback() {
        MatchOutcome fuzzy =
                new MatchOutcome("fuzzy", FAQ_ID, SERIES_ID, "FUZZY", "FUZZY", 0.93, faq);
        when(faqService.matchWithMetrics(any(), eq("年假如何申请"), eq("QUERY_FALLBACK")))
                .thenReturn(fuzzy);
        KbSkillService service = service(settings("on"), faqService);
        Map<String, Object> data =
                invoke(
                        service,
                        Map.of("query", "年假如何申请", "series_ids", List.of(SERIES_ID)));

        assertEquals(Boolean.TRUE, data.get("faq_matched"));
        assertEquals("QUERY_FALLBACK", data.get("match_source"));
        Map<?, ?> hit =
                (Map<?, ?>) ((List<?>) ((Map<?, ?>) ((List<?>) data.get("results")).get(0)).get("hits")).get(0);
        assertEquals(List.of("FAQ_FUZZY"), hit.get("routes"));
        assertEquals("FUZZY", ((Map<?, ?>) data.get("diagnostics")).get("match_type"));
        verify(embeddingService, never()).embedQuery(anyString());
    }

    @Test
    @DisplayName("original_query 超过 500 字视为 too_long，跳过匹配并回落检索")
    void tooLongOriginalSkipsFaqAndFallsBackToRag() {
        KbSkillService service = service(settings("on"), faqService);
        Map<String, Object> data =
                invoke(
                        service,
                        Map.of(
                                "query", "年假怎么申请",
                                "original_query", "长".repeat(501),
                                "series_ids", List.of(SERIES_ID)));

        verify(faqService).recordResult(eq("too_long"), eq("ORIGINAL"), anyLong());
        verify(faqService, never()).matchWithMetrics(any(), any(), any());
        verify(embeddingService).embedQuery("年假怎么申请");
        verify(retrievalService).search(eq(SERIES_ID), any(), eq(user), any());
        assertEquals(Boolean.FALSE, data.get("faq_matched"));
        assertEquals("ORIGINAL", data.get("match_source"));
        Map<?, ?> diagnostics = (Map<?, ?>) data.get("diagnostics");
        assertEquals("ORIGINAL", diagnostics.get("match_source"));
        assertEquals("too_long", diagnostics.get("result"));
    }

    @Test
    @DisplayName("FAQ 匹配异常回落 RAG 并标记 result=error；未命中/歧义同样回落")
    void matchExceptionAndMissFallBackToRag() {
        when(faqService.matchWithMetrics(any(), eq("年假如何申请？"), eq("ORIGINAL")))
                .thenThrow(new IllegalStateException("boom"));
        KbSkillService service = service(settings("on"), faqService);
        Map<String, Object> data =
                invoke(
                        service,
                        Map.of(
                                "query", "年假怎么申请",
                                "original_query", "年假如何申请？",
                                "series_ids", List.of(SERIES_ID)));

        assertEquals(Boolean.FALSE, data.get("faq_matched"));
        Map<?, ?> diagnostics = (Map<?, ?>) data.get("diagnostics");
        assertEquals("error", diagnostics.get("result"));
        verify(embeddingService).embedQuery("年假怎么申请");
        verify(retrievalService).search(eq(SERIES_ID), any(), eq(user), any());

        when(faqService.matchWithMetrics(any(), eq("年假如何申请？"), eq("ORIGINAL")))
                .thenReturn(MatchOutcome.miss("ambiguous"));
        Map<String, Object> ambiguous =
                invoke(
                        service,
                        Map.of(
                                "query", "年假怎么申请",
                                "original_query", "年假如何申请？",
                                "series_ids", List.of(SERIES_ID)));
        assertEquals(Boolean.FALSE, ambiguous.get("faq_matched"));
        assertEquals(
                "ambiguous", ((Map<?, ?>) ambiguous.get("diagnostics")).get("result"));
    }

    @Test
    @DisplayName("权限拒绝先于 FAQ 匹配，不调用 FAQ 与嵌入")
    void permissionDeniedBeforeFaq() {
        when(seriesService.getAll(anyCollection(), eq(user))).thenReturn(Map.of());
        KbSkillService service = service(settings("on"), faqService);

        assertThrows(
                PayrollForbiddenException.class,
                () ->
                        invoke(
                                service,
                                Map.of("query", "年假如何申请？", "series_ids", List.of(SERIES_ID))));
        verifyNoInteractions(faqService);
        verify(embeddingService, never()).embedQuery(anyString());
    }

    private Map<String, Object> invoke(KbSkillService service, Map<String, Object> args) {
        Object result = service.execute(user, KbQueryTools.KB_SEARCH, new HashMap<>(args));
        assertTrue(result instanceof Map<?, ?>, "unexpected result: " + result);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result;
        return data;
    }

    private static KbFaqSettings settings(String mode) {
        return new KbFaqSettings(mode, 0.86, 0.04, 6, 2000);
    }

    private KbSkillService service(
            KbFaqSettings faqSettings, KbFaqService faqService) {
        return new KbSkillService(
                seriesService,
                null,
                null,
                null,
                null,
                null,
                permissionService,
                retrievalService,
                embeddingService,
                faqService,
                faqSettings,
                null,
                (ExecutorService) null,
                5,
                false,
                1500);
    }
}
