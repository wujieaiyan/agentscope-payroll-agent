package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.DbMappers;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.kb.KbDtos.FaqView;
import io.agentscope.examples.payroll.kb.KbDtos.PageResult;
import io.agentscope.examples.payroll.kb.KbDtos.SaveFaqRequest;
import io.agentscope.examples.payroll.kb.KbEnums.FaqStatus;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.KbRole;
import io.agentscope.examples.payroll.kb.KbEnums.SeriesStatus;
import io.agentscope.examples.payroll.kb.KbEnums.SubjectType;
import io.agentscope.examples.payroll.kb.KbModels.Faq;
import io.agentscope.examples.payroll.kb.KbModels.FaqTerm;
import io.agentscope.examples.payroll.kb.KbModels.Series;
import io.agentscope.examples.payroll.service.AuditService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** FAQ 管理服务与匹配（规格 §4.1–§4.3）：CRUD、revision 冲突、词条校验、权限、审计与匹配。 */
@Tag("integration")
class KbFaqServiceTest {

    private PayrollDatabase database;
    private PayrollMappers mappers;
    private KbSeriesStore seriesStore;
    private KbMemberStore memberStore;
    private KbFaqStore faqStore;
    private KbFaqWriteService writeService;
    private AuditService audit;
    private KbPermissionService permissions;
    private KbFaqSettings settings;
    private KbFaqService service;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("kb-faq-" + UUID.randomUUID());
        mappers = PayrollMappers.forDatabase(database);
        seriesStore = mappers.kbSeriesStore();
        memberStore = mappers.kbMemberStore();
        faqStore = mappers.kbFaqStore();
        writeService =
                DbMappers.transactional(
                        new KbFaqWriteService(faqStore), mappers.transactionManager());
        audit = mock(AuditService.class);
        permissions = new KbPermissionService(seriesStore, memberStore);
        settings = settings(0.86, 0.04, 6, 2000);
        service =
                new KbFaqService(
                        faqStore, writeService, permissions, audit, seriesStore, settings);
    }

    @Test
    @DisplayName("创建/更新/物理删除；revision 递增且 PUT/DELETE 携带旧 revision 返回当前版本")
    void crudLifecycleAndRevisionConflict() {
        long seriesId = seedSeries("人事政策", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");
        LocalDate from = LocalDate.of(2026, 1, 1);
        LocalDate to = LocalDate.of(2026, 12, 31);

        FaqView created =
                service.create(
                        seriesId,
                        new SaveFaqRequest(
                                " 年假如何申请？ ",
                                " 员工年假按工龄计算。 ",
                                "ACTIVE",
                                from,
                                to,
                                List.of("年假申请", "年休假")),
                        editor);
        assertTrue(created.id() > 0);
        assertEquals(seriesId, created.seriesId());
        assertEquals("年假如何申请？", created.question());
        assertEquals("员工年假按工龄计算。", created.answer());
        assertEquals("ACTIVE", created.status());
        assertEquals(from, created.effectiveFrom());
        assertEquals(to, created.effectiveTo());
        assertEquals(1L, created.revision());
        assertEquals(List.of("年假申请", "年休假"), created.aliases());
        ArgumentCaptor<Object> createCaptor = ArgumentCaptor.forClass(Object.class);
        verify(audit)
                .record(
                        eq("kb.faq.create"),
                        eq("kb_faq"),
                        eq(String.valueOf(created.id())),
                        isNull(),
                        createCaptor.capture());
        Map<?, ?> createdSnap = (Map<?, ?>) createCaptor.getValue();
        assertEquals(created.id(), ((Number) createdSnap.get("faq_id")).longValue());
        assertEquals(seriesId, ((Number) createdSnap.get("series_id")).longValue());
        assertEquals("ACTIVE", createdSnap.get("status"));
        assertEquals(2, ((Number) createdSnap.get("alias_count")).intValue());
        assertEquals(1, ((Number) createdSnap.get("revision")).intValue());
        assertEquals(
                KbFaqMatcher.sha256Hex("年假如何申请？"), createdSnap.get("question_hash"));
        assertEquals(
                KbFaqMatcher.sha256Hex("员工年假按工龄计算。"), createdSnap.get("answer_hash"));
        assertEquals(
                "员工年假按工龄计算。".length(),
                ((Number) createdSnap.get("answer_length")).intValue());
        assertFalse(createdSnap.containsValue("年假如何申请？"));
        assertFalse(createdSnap.containsValue("员工年假按工龄计算。"));

        FaqView updated =
                service.update(
                        seriesId,
                        created.id(),
                        1L,
                        new SaveFaqRequest(
                                "年假天数怎么计算？",
                                "按工龄分档计算。",
                                "DISABLED",
                                null,
                                null,
                                List.of("年假天数")),
                        editor);
        assertEquals(2L, updated.revision());
        assertEquals("年假天数怎么计算？", updated.question());
        assertEquals("DISABLED", updated.status());
        assertEquals(List.of("年假天数"), updated.aliases());
        assertNull(updated.effectiveFrom());
        ArgumentCaptor<Object> beforeCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> afterCaptor = ArgumentCaptor.forClass(Object.class);
        verify(audit)
                .record(
                        eq("kb.faq.update"),
                        eq("kb_faq"),
                        eq(String.valueOf(created.id())),
                        beforeCaptor.capture(),
                        afterCaptor.capture());
        Map<?, ?> beforeSnap = (Map<?, ?>) beforeCaptor.getValue();
        Map<?, ?> afterSnap = (Map<?, ?>) afterCaptor.getValue();
        assertEquals(1, ((Number) beforeSnap.get("revision")).intValue());
        assertEquals(2, ((Number) afterSnap.get("revision")).intValue());
        assertEquals(2, ((Number) beforeSnap.get("alias_count")).intValue());
        assertEquals(1, ((Number) afterSnap.get("alias_count")).intValue());

        PayrollConflictException staleUpdate =
                assertThrows(
                        PayrollConflictException.class,
                        () ->
                                service.update(
                                        seriesId,
                                        created.id(),
                                        1L,
                                        new SaveFaqRequest(
                                                "改写", "改写", "ACTIVE", null, null, null),
                                        editor));
        assertEquals("2", staleUpdate.currentRevision());

        PayrollConflictException staleDelete =
                assertThrows(
                        PayrollConflictException.class,
                        () -> service.delete(seriesId, created.id(), 1L, editor));
        assertEquals("2", staleDelete.currentRevision());

        service.delete(seriesId, created.id(), 2L, editor);
        assertTrue(faqStore.findById(created.id(), seriesId).isEmpty());
        assertTrue(faqStore.findTermsByFaqIds(List.of(created.id())).isEmpty());
        ArgumentCaptor<Object> deleteBefore = ArgumentCaptor.forClass(Object.class);
        verify(audit)
                .record(
                        eq("kb.faq.delete"),
                        eq("kb_faq"),
                        eq(String.valueOf(created.id())),
                        deleteBefore.capture(),
                        isNull());
        assertEquals(
                2, ((Number) ((Map<?, ?>) deleteBefore.getValue()).get("revision")).intValue());
    }

    @Test
    @DisplayName("跨系列访问同一 faqId 按不存在处理")
    void faqIdIsScopedBySeries() {
        long seriesA = seedSeries("制度A", SeriesStatus.ACTIVE);
        long seriesB = seedSeries("制度B", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");
        FaqView created = service.create(seriesA, request("年假如何申请？", "答案A"), editor);

        PayrollException error =
                assertThrows(
                        PayrollException.class,
                        () ->
                                service.update(
                                        seriesB,
                                        created.id(),
                                        1L,
                                        request("越权修改", "答案"),
                                        editor));
        assertEquals("FAQ 不存在", error.getMessage());
        assertThrows(
                PayrollException.class,
                () -> service.delete(seriesB, created.id(), 1L, editor));
        assertTrue(faqStore.findById(created.id(), seriesA).isPresent());
    }

    @Test
    @DisplayName("字段校验：问题/答案长度、别名数量与空值、日期区间、状态与规范化空串")
    void validationRejectsInvalidPayload() {
        long seriesId = seedSeries("校验库", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");

        assertThrows(PayrollException.class, () -> service.create(seriesId, null, editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest(" ", "答案", "ACTIVE", null, null, null),
                                editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest(
                                        "问".repeat(501), "答案", "ACTIVE", null, null, null),
                                editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest("　！！ ", "答案", "ACTIVE", null, null, null),
                                editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest("问题", " ", "ACTIVE", null, null, null),
                                editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest(
                                        "问题", "答".repeat(2001), "ACTIVE", null, null, null),
                                editor));
        List<String> elevenAliases = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            elevenAliases.add("别名" + i);
        }
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest(
                                        "问题", "答案", "ACTIVE", null, null, elevenAliases),
                                editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest(
                                        "问题", "答案", "ACTIVE", null, null, List.of("　！！ ")),
                                editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest(
                                        "问题",
                                        "答案",
                                        "ACTIVE",
                                        LocalDate.of(2026, 2, 1),
                                        LocalDate.of(2026, 1, 1),
                                        null),
                                editor));
        assertThrows(
                PayrollException.class,
                () ->
                        service.create(
                                seriesId,
                                new SaveFaqRequest("问题", "答案", "ARCHIVED", null, null, null),
                                editor));
        verify(audit, never()).record(any(), any(), any(), any(), any());
        assertEquals(0, faqStore.count(seriesId, null, null));
    }

    @Test
    @DisplayName("同系列重复词条 409 预检；问题与别名重复时别名去重；跨系列允许同问")
    void duplicateTermsConflictWithinSeriesOnly() {
        long seriesA = seedSeries("制度A", SeriesStatus.ACTIVE);
        long seriesB = seedSeries("制度B", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");

        FaqView first =
                service.create(
                        seriesA,
                        new SaveFaqRequest(
                                "年假如何申请？",
                                "答案A",
                                "ACTIVE",
                                null,
                                null,
                                List.of("休假", "年假如何申请", "休假")),
                        editor);
        assertEquals(List.of("休假"), first.aliases());

        PayrollConflictException conflict =
                assertThrows(
                        PayrollConflictException.class,
                        () ->
                                service.create(
                                        seriesA,
                                        new SaveFaqRequest(
                                                "病假如何申请？",
                                                "答案B",
                                                "ACTIVE",
                                                null,
                                                null,
                                                List.of("年假如何申请")),
                                        editor));
        assertTrue(conflict.getMessage().contains("年假如何申请"), conflict.getMessage());
        assertTrue(
                conflict.getMessage().contains("#" + first.id()), conflict.getMessage());

        FaqView secondSeries =
                service.create(
                        seriesB,
                        new SaveFaqRequest("年假如何申请？", "答案B", "ACTIVE", null, null, null),
                        editor);
        assertEquals(seriesB, secondSeries.seriesId());
        assertEquals(1, faqStore.count(seriesA, null, null));
    }

    @Test
    @DisplayName("数据库唯一键冲突在事务内转换 409 并回滚 FAQ 行与旧词条")
    void duplicateKeyRollsBackWholeTransaction() {
        long seriesId = seedSeries("回滚库", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");
        FaqView first = service.create(seriesId, request("年假如何申请？", "答案A"), editor);

        String conflictHash = KbFaqMatcher.sha256Hex(KbFaqMatcher.normalize("年假如何申请？"));
        Faq draft =
                new Faq(
                        0L,
                        seriesId,
                        "全新问题",
                        "全新答案",
                        FaqStatus.ACTIVE.name(),
                        null,
                        null,
                        1L,
                        102L,
                        102L,
                        null,
                        null);
        List<FaqTerm> conflictingTerms =
                List.of(
                        new FaqTerm(0L, 0L, seriesId, "QUESTION", "全新问题", "全新问题", KbFaqMatcher.sha256Hex("全新问题"), null),
                        new FaqTerm(0L, 0L, seriesId, "ALIAS", "年假如何申请？", "年假如何申请", conflictHash, null));
        PayrollConflictException createConflict =
                assertThrows(
                        PayrollConflictException.class,
                        () -> writeService.create(draft, conflictingTerms));
        assertTrue(createConflict.getMessage().contains("年假如何申请"), createConflict.getMessage());
        assertEquals(1, faqStore.count(seriesId, null, null));
        assertEquals(0, faqStore.count(seriesId, "%全新问题%", null));

        FaqView second =
                service.create(
                        seriesId,
                        request("病假如何申请？", "答案B"),
                        editor);
        Faq updates =
                new Faq(
                        0L,
                        seriesId,
                        "病假新问法",
                        "新答案",
                        FaqStatus.ACTIVE.name(),
                        null,
                        null,
                        1L,
                        102L,
                        102L,
                        null,
                        null);
        List<FaqTerm> updateTerms =
                List.of(
                        new FaqTerm(0L, 0L, seriesId, "QUESTION", "病假新问法", "病假新问法", KbFaqMatcher.sha256Hex("病假新问法"), null),
                        new FaqTerm(0L, 0L, seriesId, "ALIAS", "年假如何申请？", "年假如何申请", conflictHash, null));
        PayrollConflictException updateConflict =
                assertThrows(
                        PayrollConflictException.class,
                        () -> writeService.update(second.id(), seriesId, 1L, updates, updateTerms));
        assertTrue(updateConflict.getMessage().contains("年假如何申请"), updateConflict.getMessage());
        Faq afterRollback = faqStore.findById(second.id(), seriesId).orElseThrow();
        assertEquals("病假如何申请？", afterRollback.question());
        assertEquals(1L, afterRollback.revision());
        List<String> termTexts =
                faqStore.findTermsByFaqIds(List.of(second.id())).stream()
                        .map(FaqTerm::termText)
                        .toList();
        assertEquals(List.of("病假如何申请？"), termTexts);
        assertTrue(faqStore.findById(first.id(), seriesId).isPresent());
    }

    @Test
    @DisplayName("权限：OUTSIDER 读 403、READER 写 403；不存在或软删系列返回业务异常")
    void permissionsAndSeriesGuards() {
        long seriesId = seedSeries("权限库", SeriesStatus.ACTIVE);
        memberStore.upsert(seriesId, SubjectType.USER, 101L, KbRole.READER, 7L);
        memberStore.upsert(seriesId, SubjectType.USER, 102L, KbRole.EDITOR, 7L);
        AuthUser reader = user(101L, "reader");
        AuthUser editor = user(102L, "editor");
        AuthUser outsider = user(199L, "outsider");
        FaqView created = service.create(seriesId, request("年假如何申请？", "答案"), editor);

        assertEquals(1, service.list(seriesId, null, null, 1, 20, reader).total());
        assertThrows(PayrollForbiddenException.class, () -> service.list(seriesId, null, null, 1, 20, outsider));
        assertThrows(
                PayrollForbiddenException.class,
                () -> service.create(seriesId, request("问题", "答案"), reader));
        assertThrows(
                PayrollForbiddenException.class,
                () -> service.update(seriesId, created.id(), 1L, request("问题", "答案"), reader));
        assertThrows(
                PayrollForbiddenException.class,
                () -> service.delete(seriesId, created.id(), 1L, reader));

        AuthUser system = AuthUser.system();
        PayrollException missing =
                assertThrows(
                        PayrollException.class,
                        () -> service.list(999_999L, null, null, 1, 20, system));
        assertEquals("知识库不存在或已删除", missing.getMessage());

        long deletedSeries = seedSeries("已删库", SeriesStatus.ACTIVE);
        seriesStore.softDelete(deletedSeries);
        assertThrows(
                PayrollException.class,
                () -> service.list(deletedSeries, null, null, 1, 20, system));
        assertThrows(
                PayrollException.class,
                () -> service.create(deletedSeries, request("问题", "答案"), system));
    }

    @Test
    @DisplayName("列表支持关键词（含别名）、状态过滤与分页，并回显别名")
    void listFiltersKeywordStatusAndPaging() {
        long seriesId = seedSeries("列表库", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");
        FaqView annual =
                service.create(
                        seriesId,
                        new SaveFaqRequest(
                                "年假如何申请？",
                                "答案1",
                                "ACTIVE",
                                null,
                                null,
                                List.of("带薪休假")),
                        editor);
        service.create(
                seriesId,
                new SaveFaqRequest(
                        "病假如何申请？",
                        "答案2",
                        "DISABLED",
                        null,
                        null,
                        List.of("医疗期")),
                editor);
        service.create(
                seriesId,
                new SaveFaqRequest("工资几号发放？", "答案3", "ACTIVE", null, null, null),
                editor);

        PageResult<FaqView> firstPage = service.list(seriesId, null, null, 1, 2, editor);
        assertEquals(3L, firstPage.total());
        assertEquals(2, firstPage.items().size());
        PageResult<FaqView> secondPage = service.list(seriesId, null, null, 2, 2, editor);
        assertEquals(3L, secondPage.total());
        assertEquals(1, secondPage.items().size());
        assertFalse(firstPage.items().get(0).id() == secondPage.items().get(0).id());

        PageResult<FaqView> byQuestion = service.list(seriesId, "年假", null, 1, 20, editor);
        assertEquals(1L, byQuestion.total());
        assertEquals(annual.id(), byQuestion.items().get(0).id());
        assertEquals(List.of("带薪休假"), byQuestion.items().get(0).aliases());

        PageResult<FaqView> byAlias = service.list(seriesId, "医疗期", null, 1, 20, editor);
        assertEquals(1L, byAlias.total());
        assertEquals("病假如何申请？", byAlias.items().get(0).question());

        PageResult<FaqView> disabled = service.list(seriesId, null, "disabled", 1, 20, editor);
        assertEquals(1L, disabled.total());
        assertEquals("DISABLED", disabled.items().get(0).status());

        PageResult<FaqView> escaped = service.list(seriesId, "%", null, 1, 20, editor);
        assertEquals(0L, escaped.total());
    }

    @Test
    @DisplayName("匹配：精确、别名、生效窗/禁用/非 ACTIVE 过滤与短输入回落 miss")
    void matchExactAliasAndEffectiveFilters() {
        long seriesId = seedSeries("匹配库", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");
        LocalDate today = LocalDate.of(2026, 12, 16);
        FaqView effective =
                service.create(
                        seriesId,
                        new SaveFaqRequest(
                                "年假如何申请？",
                                "按工龄计算。",
                                "ACTIVE",
                                today.minusDays(1),
                                today.plusDays(10),
                                List.of("年假申请流程")),
                        editor);
        service.create(
                seriesId,
                new SaveFaqRequest(
                        "病假如何申请？",
                        "需提供证明。",
                        "ACTIVE",
                        today.plusDays(1),
                        null,
                        null),
                editor);
        service.create(
                seriesId,
                new SaveFaqRequest(
                        "经费报销流程",
                        "提交发票。",
                        "DISABLED",
                        null,
                        null,
                        null),
                editor);
        List<Series> targets = List.of(seriesStore.findById(seriesId, false).orElseThrow());

        KbFaqService.MatchOutcome exact = service.match(targets, "  年假如何申请？？ ", today);
        assertTrue(exact.hit());
        assertEquals("exact", exact.result());
        assertEquals("EXACT", exact.matchType());
        assertEquals(effective.id(), exact.faqId());
        assertEquals(1.0, exact.score(), 0.0001);

        KbFaqService.MatchOutcome alias = service.match(targets, "年假申请流程", today);
        assertTrue(alias.hit());
        assertEquals("alias", alias.result());
        assertEquals("ALIAS", alias.matchType());
        assertEquals(effective.id(), alias.faqId());

        assertEquals("miss", service.match(targets, "病假如何申请", today).result());
        assertEquals("miss", service.match(targets, "经费报销流程", today).result());
        assertEquals("miss", service.match(targets, "年假", today).result());
        assertEquals("miss", service.match(targets, "  ！！ ", today).result());
        assertEquals("miss", service.match(List.of(), "年假如何申请", today).result());

        long draftSeries = seedSeries("草稿库", SeriesStatus.DRAFT);
        service.create(draftSeries, request("年假如何申请？", "草稿答案"), editor);
        List<Series> draftTargets =
                List.of(seriesStore.findById(draftSeries, false).orElseThrow());
        assertEquals("miss", service.match(draftTargets, "年假如何申请？", today).result());

        LocalDate beforeEffective = today.minusDays(5);
        assertEquals("miss", service.match(targets, "年假如何申请？", beforeEffective).result());
    }

    @Test
    @DisplayName("匹配：模糊 Dice、歧义、候选上限与阈值回落")
    void matchFuzzyAmbiguityAndLimits() {
        long seriesId = seedSeries("模糊库", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");
        LocalDate today = LocalDate.of(2026, 12, 16);
        FaqView fuzzy =
                service.create(
                        seriesId,
                        request("员工年假申请需要提交哪些材料证明", "需提交申请表与证明。"),
                        editor);
        List<Series> targets = List.of(seriesStore.findById(seriesId, false).orElseThrow());

        // 仅尾字不同：15 个二元组中 14 个相同 → Dice = 28/30 ≈ 0.9333
        KbFaqService.MatchOutcome hit =
                service.match(targets, "员工年假申请需要提交哪些材料证件", today);
        assertTrue(hit.hit());
        assertEquals("fuzzy", hit.result());
        assertEquals("FUZZY", hit.matchType());
        assertEquals(fuzzy.id(), hit.faqId());
        assertTrue(hit.score() >= 0.86 && hit.score() < 1.0, "score=" + hit.score());

        long otherSeries = seedSeries("其他库", SeriesStatus.ACTIVE);
        service.create(otherSeries, request("病假申请流程是什么", "病假流程。"), editor);
        List<Series> unrelated =
                List.of(seriesStore.findById(otherSeries, false).orElseThrow());
        assertEquals(
                "miss", service.match(unrelated, "员工年假申请需要提交哪些材料证件", today).result());

        long twinA = seedSeries("同问A", SeriesStatus.ACTIVE);
        long twinB = seedSeries("同问B", SeriesStatus.ACTIVE);
        service.create(twinA, request("员工年假申请需要提交哪些材料证明", "A"), editor);
        service.create(twinB, request("员工年假申请需要提交哪些材料证明", "B"), editor);
        List<Series> twins =
                List.of(
                        seriesStore.findById(twinA, false).orElseThrow(),
                        seriesStore.findById(twinB, false).orElseThrow());
        assertEquals("ambiguous", service.match(twins, "员工年假申请需要提交哪些材料证明", today).result());
        assertEquals("ambiguous", service.match(twins, "员工年假申请需要提交哪些材料证件", today).result());

        KbFaqService limited =
                new KbFaqService(
                        faqStore,
                        writeService,
                        permissions,
                        audit,
                        seriesStore,
                        settings(0.86, 0.04, 6, 1));
        long limitedSeries = seedSeries("限额库", SeriesStatus.ACTIVE);
        service.create(
                limitedSeries,
                new SaveFaqRequest(
                        "员工年假申请需要提交哪些材料证明",
                        "答案",
                        "ACTIVE",
                        null,
                        null,
                        List.of("年假材料清单")),
                editor);
        List<Series> limitedTargets =
                List.of(seriesStore.findById(limitedSeries, false).orElseThrow());
        assertEquals(
                "candidate_limit",
                limited.match(limitedTargets, "员工年假申请需要提交哪些材料证件", today).result());

        KbFaqService strict =
                new KbFaqService(
                        faqStore,
                        writeService,
                        permissions,
                        audit,
                        seriesStore,
                        settings(0.99, 0.04, 6, 2000));
        assertEquals(
                "miss", strict.match(targets, "员工年假申请需要提交哪些材料证件", today).result());
    }

    @Test
    @DisplayName("删除系列时同一事务清理 FAQ 与词条")
    void deleteSeriesCascadesFaqs() {
        long seriesId = seedSeries("级联库", SeriesStatus.ACTIVE);
        AuthUser editor = user(102L, "editor");
        FaqView created =
                service.create(
                        seriesId,
                        new SaveFaqRequest(
                                "年假如何申请？",
                                "答案",
                                "ACTIVE",
                                null,
                                null,
                                List.of("年假申请")),
                        editor);
        KbIndexStateTx tx =
                new KbIndexStateTx(
                        mappers.kbDocumentStore(),
                        mappers.kbChunkStore(),
                        mappers.kbTagStore(),
                        faqStore,
                        mappers.kbTaskStore(),
                        memberStore,
                        mappers.kbConfigStore(),
                        mappers.kbDirectoryStore(),
                        seriesStore,
                        mappers.kbEsSyncStore(),
                        new KbEsSyncSettings(
                                true, true, false, 15, 20, 60, 3, 30, 1800, 10, 200, 60, 7));

        tx.deleteSeriesState(seriesId);

        assertTrue(faqStore.findById(created.id(), seriesId).isEmpty());
        assertEquals(0, faqStore.count(seriesId, null, null));
        assertTrue(
                faqStore
                        .findTermsBySeriesAndHashes(
                                seriesId,
                                List.of(
                                        KbFaqMatcher.sha256Hex("年假如何申请？"),
                                        KbFaqMatcher.sha256Hex("年假申请")))
                        .isEmpty());
    }

    private static KbFaqSettings settings(
            double fuzzyThreshold, double ambiguityMargin, int minLength, int maxTerms) {
        return new KbFaqSettings(
                "on", fuzzyThreshold, ambiguityMargin, minLength, maxTerms);
    }

    private static SaveFaqRequest request(String question, String answer) {
        return new SaveFaqRequest(question, answer, "ACTIVE", null, null, null);
    }

    private static AuthUser user(long id, String username) {
        return new AuthUser(
                id, username, username, "USER", "普通用户", null, null, Set.of("kb:read"));
    }

    private long seedSeries(String name, SeriesStatus status) {
        long seriesId =
                seriesStore
                        .insert(
                                new Series(
                                        0L,
                                        name,
                                        "",
                                        1L,
                                        7L,
                                        IndexStrategy.HYBRID,
                                        status,
                                        null,
                                        0,
                                        0,
                                        0,
                                        0L,
                                        1L,
                                        null,
                                        null,
                                        null))
                        .id();
        memberStore.upsert(seriesId, SubjectType.USER, 102L, KbRole.EDITOR, 7L);
        return seriesId;
    }
}
