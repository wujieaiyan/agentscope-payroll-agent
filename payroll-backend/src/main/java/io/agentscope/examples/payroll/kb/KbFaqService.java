package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.kb.KbDtos.FaqView;
import io.agentscope.examples.payroll.kb.KbDtos.PageResult;
import io.agentscope.examples.payroll.kb.KbDtos.SaveFaqRequest;
import io.agentscope.examples.payroll.kb.KbEnums.FaqStatus;
import io.agentscope.examples.payroll.kb.KbEnums.FaqTermType;
import io.agentscope.examples.payroll.kb.KbEnums.SeriesStatus;
import io.agentscope.examples.payroll.kb.KbFaqStore.CandidateTerm;
import io.agentscope.examples.payroll.kb.KbFaqStore.MatchedTerm;
import io.agentscope.examples.payroll.kb.KbFaqStore.TermRef;
import io.agentscope.examples.payroll.kb.KbModels.Faq;
import io.agentscope.examples.payroll.kb.KbModels.FaqTerm;
import io.agentscope.examples.payroll.service.AuditService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 知识库 FAQ：管理读写、词条规范化校验、审计快照与高置信匹配。 */
@Service
public class KbFaqService {

    private static final Logger log = LoggerFactory.getLogger(KbFaqService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_ALIASES = 10;
    private static final int MAX_PAGE_SIZE = 100;
    private static final Map<String, Timer> TIMERS = new ConcurrentHashMap<>();

    public record MatchOutcome(
            String result,
            Long faqId,
            Long seriesId,
            String matchType,
            String termType,
            double score,
            Faq faq) {

        public boolean hit() {
            return faq != null
                    && ("exact".equals(result) || "alias".equals(result) || "fuzzy".equals(result));
        }

        public static MatchOutcome miss(String result) {
            return new MatchOutcome(result, null, null, null, null, 0.0, null);
        }
    }

    private record Prepared(Faq draft, List<FaqTerm> terms, List<String> aliases) {}

    private final KbFaqStore store;
    private final KbFaqWriteService writeService;
    private final KbPermissionService permissionService;
    private final AuditService auditService;
    private final KbSeriesStore seriesStore;
    private final KbFaqSettings settings;

    public KbFaqService(
            KbFaqStore store,
            KbFaqWriteService writeService,
            KbPermissionService permissionService,
            AuditService auditService,
            KbSeriesStore seriesStore,
            KbFaqSettings settings) {
        this.store = store;
        this.writeService = writeService;
        this.permissionService = permissionService;
        this.auditService = auditService;
        this.seriesStore = seriesStore;
        this.settings = settings;
    }

    public PageResult<FaqView> list(
            long seriesId, String keyword, String status, int page, int size, AuthUser user) {
        permissionService.requireRead(seriesId, user);
        requireSeries(seriesId);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(MAX_PAGE_SIZE, size));
        String keywordPattern = keywordPattern(keyword);
        String statusFilter = statusFilter(status);
        int total = store.count(seriesId, keywordPattern, statusFilter);
        if (total == 0) {
            return new PageResult<>(List.of(), 0, safePage, safeSize);
        }
        List<Faq> rows =
                store.list(
                        seriesId,
                        keywordPattern,
                        statusFilter,
                        safeSize,
                        (safePage - 1) * safeSize);
        Map<Long, List<String>> aliases = aliasesByFaq(rows);
        List<FaqView> items =
                rows.stream()
                        .map(faq -> view(faq, aliases.getOrDefault(faq.id(), List.of())))
                        .toList();
        return new PageResult<>(items, total, safePage, safeSize);
    }

    public FaqView create(long seriesId, SaveFaqRequest request, AuthUser user) {
        permissionService.requireMaintain(seriesId, user);
        requireSeries(seriesId);
        Prepared prepared = prepare(seriesId, request, user.id(), 1);
        precheckTerms(seriesId, prepared.terms(), null);
        long faqId = writeService.create(prepared.draft(), prepared.terms());
        Faq created =
                store.findById(faqId, seriesId)
                        .orElseThrow(() -> new IllegalStateException("FAQ 创建后读取失败"));
        List<String> savedAliases = aliasesOf(created.id());
        FaqView view = view(created, savedAliases);
        auditService.record(
                "kb.faq.create",
                "kb_faq",
                String.valueOf(faqId),
                null,
                snapshot(created, savedAliases));
        return view;
    }

    public FaqView update(
            long seriesId, long faqId, long revision, SaveFaqRequest request, AuthUser user) {
        permissionService.requireMaintain(seriesId, user);
        requireSeries(seriesId);
        Faq current = requireFaq(faqId, seriesId);
        if (current.revision() != revision) {
            throw revisionConflict(current.revision());
        }
        List<String> beforeAliases = aliasesOf(faqId);
        Map<String, Object> before = snapshot(current, beforeAliases);
        Prepared prepared = prepare(seriesId, request, user.id(), revision);
        precheckTerms(seriesId, prepared.terms(), faqId);
        Faq updates = prepared.draft();
        writeService.update(faqId, seriesId, revision, updates, prepared.terms());
        Faq updated = requireFaq(faqId, seriesId);
        List<String> afterAliases = aliasesOf(faqId);
        FaqView view = view(updated, afterAliases);
        auditService.record(
                "kb.faq.update",
                "kb_faq",
                String.valueOf(faqId),
                before,
                snapshot(updated, afterAliases));
        return view;
    }

    public void delete(long seriesId, long faqId, long revision, AuthUser user) {
        permissionService.requireMaintain(seriesId, user);
        requireSeries(seriesId);
        Faq current = requireFaq(faqId, seriesId);
        if (current.revision() != revision) {
            throw revisionConflict(current.revision());
        }
        List<String> aliases = aliasesOf(faqId);
        Map<String, Object> before = snapshot(current, aliases);
        writeService.delete(faqId, seriesId, revision);
        auditService.record("kb.faq.delete", "kb_faq", String.valueOf(faqId), before, null);
    }

    /** 高置信匹配：精确/别名一次查询，未命中时按库做词条级 Dice 模糊匹配。 */
    public MatchOutcome match(List<KbModels.Series> targets, String input, LocalDate today) {
        String normalized = KbFaqMatcher.normalize(input);
        if (targets == null || targets.isEmpty() || normalized.isEmpty()) {
            return MatchOutcome.miss("miss");
        }
        List<Long> activeIds =
                targets.stream()
                        .filter(series -> series.status() == SeriesStatus.ACTIVE)
                        .map(KbModels.Series::id)
                        .distinct()
                        .toList();
        if (activeIds.isEmpty()) {
            return MatchOutcome.miss("miss");
        }
        String hash = KbFaqMatcher.sha256Hex(normalized);
        List<MatchedTerm> matched = store.findEffectiveTerms(activeIds, List.of(hash), today);
        if (!matched.isEmpty()) {
            Map<Long, MatchedTerm> distinct = new LinkedHashMap<>();
            for (MatchedTerm term : matched) {
                distinct.putIfAbsent(term.faqId(), term);
            }
            if (distinct.size() > 1) {
                return MatchOutcome.miss("ambiguous");
            }
            MatchedTerm term = distinct.values().iterator().next();
            Faq faq = store.findById(term.faqId(), term.seriesId()).orElse(null);
            if (faq == null) {
                return MatchOutcome.miss("miss");
            }
            boolean alias = FaqTermType.ALIAS.name().equals(term.termType());
            return new MatchOutcome(
                    alias ? "alias" : "exact",
                    faq.id(),
                    faq.seriesId(),
                    alias ? "ALIAS" : "EXACT",
                    term.termType(),
                    1.0,
                    faq);
        }

        int codePoints = normalized.codePointCount(0, normalized.length());
        if (codePoints < settings.fuzzyMinLength()) {
            return MatchOutcome.miss("miss");
        }
        Set<String> inputBigrams = KbFaqMatcher.bigrams(normalized);
        Map<Long, Double> bestByFaq = new HashMap<>();
        Map<Long, Long> seriesByFaq = new HashMap<>();
        boolean limited = false;
        for (Long seriesId : activeIds) {
            if (store.countEffectiveTerms(seriesId, today) > settings.maxTermsPerSeries()) {
                limited = true;
                continue;
            }
            for (CandidateTerm candidate : store.findEffectiveTermsBySeries(seriesId, today)) {
                double score =
                        KbFaqMatcher.dice(
                                inputBigrams, KbFaqMatcher.bigrams(candidate.normalizedTerm()));
                bestByFaq.merge(candidate.faqId(), score, Math::max);
                seriesByFaq.put(candidate.faqId(), candidate.seriesId());
            }
        }
        if (bestByFaq.isEmpty()) {
            return MatchOutcome.miss(limited ? "candidate_limit" : "miss");
        }
        List<Map.Entry<Long, Double>> ranked = new ArrayList<>(bestByFaq.entrySet());
        ranked.sort((left, right) -> Double.compare(right.getValue(), left.getValue()));
        Map.Entry<Long, Double> top = ranked.get(0);
        if (top.getValue() < settings.fuzzyThreshold()) {
            return MatchOutcome.miss(limited ? "candidate_limit" : "miss");
        }
        if (ranked.size() > 1) {
            double second = ranked.get(1).getValue();
            if (top.getValue() - second < settings.ambiguityMargin()) {
                return MatchOutcome.miss("ambiguous");
            }
        }
        Long faqId = top.getKey();
        Faq faq = store.findById(faqId, seriesByFaq.getOrDefault(faqId, 0L)).orElse(null);
        if (faq == null) {
            return MatchOutcome.miss(limited ? "candidate_limit" : "miss");
        }
        return new MatchOutcome(
                "fuzzy", faq.id(), faq.seriesId(), "FUZZY", "FUZZY", top.getValue(), faq);
    }

    /** 执行匹配并记录指标；异常时记 error 后原样抛出，由调用方决定回落。 */
    public MatchOutcome matchWithMetrics(
            List<KbModels.Series> targets, String input, String matchSource) {
        long startedNanos = System.nanoTime();
        MatchOutcome outcome;
        try {
            outcome = match(targets, input, LocalDate.now(BUSINESS_ZONE));
        } catch (RuntimeException e) {
            recordMatch("error", matchSource);
            recordLatency("error", startedNanos);
            throw e;
        }
        recordMatch(outcome.result(), matchSource);
        recordLatency(outcome.result(), startedNanos);
        if (outcome.hit()) {
            log.info(
                    "[知识库][FAQ] 命中：seriesId={}，faqId={}，matchType={}，score={}，matchSource={}，result={}",
                    outcome.seriesId(),
                    outcome.faqId(),
                    outcome.matchType(),
                    outcome.score(),
                    matchSource,
                    outcome.result());
        } else {
            log.debug(
                    "[知识库][FAQ] 未命中：matchSource={}，result={}",
                    matchSource,
                    outcome.result());
        }
        return outcome;
    }

    public void recordResult(String result, String matchSource, long startedNanos) {
        recordMatch(result, matchSource);
        recordLatency(result, startedNanos);
    }

    private void recordMatch(String result, String matchSource) {
        Counter.builder("payroll.kb.faq.match")
                .description("知识库 FAQ 匹配结果计数")
                .tags("mode", settings.modeTag(), "result", result, "match_source", matchSource)
                .register(Metrics.globalRegistry)
                .increment();
    }

    private void recordLatency(String result, long startedNanos) {
        long millis = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
        TIMERS.computeIfAbsent(
                        settings.modeTag() + "|" + result,
                        key ->
                                Timer.builder("payroll.kb.faq.latency")
                                        .description("知识库 FAQ 匹配耗时")
                                        .publishPercentileHistogram()
                                        .tag("result", result)
                                        .register(Metrics.globalRegistry))
                .record(Duration.ofMillis(millis));
    }

    private Prepared prepare(long seriesId, SaveFaqRequest request, long userId, long revision) {
        if (request == null) {
            throw new PayrollException("请求内容不能为空");
        }
        String question = request.question() == null ? "" : request.question().trim();
        if (question.isEmpty() || question.length() > 500) {
            throw new PayrollException("问题长度需在 1 到 500 个字符之间");
        }
        String normalizedQuestion = KbFaqMatcher.normalize(question);
        if (normalizedQuestion.isEmpty() || normalizedQuestion.length() > 500) {
            throw new PayrollException("问题规范化后长度需在 1 到 500 个字符之间");
        }
        String answer = request.answer() == null ? "" : request.answer().trim();
        if (answer.isEmpty() || answer.length() > 2000) {
            throw new PayrollException("答案长度需在 1 到 2000 个字符之间");
        }
        FaqStatus status = parseStatus(request.status(), FaqStatus.ACTIVE, true);
        LocalDate effectiveFrom = request.effectiveFrom();
        LocalDate effectiveTo = request.effectiveTo();
        if (effectiveFrom != null && effectiveTo != null && effectiveFrom.isAfter(effectiveTo)) {
            throw new PayrollException("生效开始日期不能晚于结束日期");
        }
        List<String> aliases = new ArrayList<>();
        if (request.aliases() != null) {
            if (request.aliases().size() > MAX_ALIASES) {
                throw new PayrollException("别名不能超过 " + MAX_ALIASES + " 个");
            }
            for (String raw : request.aliases()) {
                String alias = raw == null ? "" : raw.trim();
                if (alias.isEmpty() || alias.length() > 500) {
                    throw new PayrollException("别名长度需在 1 到 500 个字符之间");
                }
                String normalizedAlias = KbFaqMatcher.normalize(alias);
                if (normalizedAlias.isEmpty() || normalizedAlias.length() > 500) {
                    throw new PayrollException("别名规范化后长度需在 1 到 500 个字符之间");
                }
                aliases.add(alias);
            }
        }
        Faq draft =
                new Faq(
                        0L,
                        seriesId,
                        question,
                        answer,
                        status.name(),
                        effectiveFrom,
                        effectiveTo,
                        revision,
                        userId,
                        userId,
                        null,
                        null);
        List<FaqTerm> terms = buildTerms(seriesId, question, normalizedQuestion, aliases);
        return new Prepared(draft, terms, aliases);
    }

    private List<FaqTerm> buildTerms(
            long seriesId, String question, String normalizedQuestion, List<String> aliases) {
        List<FaqTerm> terms = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String questionHash = KbFaqMatcher.sha256Hex(normalizedQuestion);
        seen.add(questionHash);
        terms.add(
                new FaqTerm(
                        0L,
                        0L,
                        seriesId,
                        FaqTermType.QUESTION.name(),
                        question,
                        normalizedQuestion,
                        questionHash,
                        null));
        for (String alias : aliases) {
            String normalized = KbFaqMatcher.normalize(alias);
            String hash = KbFaqMatcher.sha256Hex(normalized);
            if (!seen.add(hash)) {
                continue;
            }
            terms.add(
                    new FaqTerm(
                            0L,
                            0L,
                            seriesId,
                            FaqTermType.ALIAS.name(),
                            alias,
                            normalized,
                            hash,
                            null));
        }
        return terms;
    }

    private void precheckTerms(long seriesId, List<FaqTerm> terms, Long selfFaqId) {
        List<String> hashes = terms.stream().map(FaqTerm::termHash).toList();
        List<TermRef> conflicts =
                store.findTermsBySeriesAndHashes(seriesId, hashes).stream()
                        .filter(ref -> selfFaqId == null || ref.faqId() != selfFaqId)
                        .toList();
        if (!conflicts.isEmpty()) {
            TermRef ref = conflicts.get(0);
            throw new PayrollConflictException(
                    "词条已存在：" + ref.termText() + "（所属 FAQ #" + ref.faqId() + "）");
        }
    }

    private Faq requireFaq(long faqId, long seriesId) {
        return store.findById(faqId, seriesId).orElseThrow(() -> new PayrollException("FAQ 不存在"));
    }

    private void requireSeries(long seriesId) {
        if (seriesStore.findById(seriesId, false).isEmpty()) {
            throw new PayrollException("知识库不存在或已删除");
        }
    }

    private Map<Long, List<String>> aliasesByFaq(Collection<Faq> faqs) {
        if (faqs.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = faqs.stream().map(Faq::id).toList();
        Map<Long, List<String>> result = new LinkedHashMap<>();
        for (FaqTerm term : store.findTermsByFaqIds(ids)) {
            if (FaqTermType.ALIAS.name().equals(term.termType())) {
                result.computeIfAbsent(term.faqId(), key -> new ArrayList<>()).add(term.termText());
            }
        }
        return result;
    }

    private List<String> aliasesOf(long faqId) {
        List<String> result = new ArrayList<>();
        for (FaqTerm term : store.findTermsByFaqIds(List.of(faqId))) {
            if (FaqTermType.ALIAS.name().equals(term.termType())) {
                result.add(term.termText());
            }
        }
        return result;
    }

    private FaqView view(Faq faq, List<String> aliases) {
        return new FaqView(
                faq.id(),
                faq.seriesId(),
                faq.question(),
                faq.answer(),
                faq.status(),
                faq.effectiveFrom(),
                faq.effectiveTo(),
                faq.revision(),
                aliases,
                faq.createdAt(),
                faq.updatedAt());
    }

    private static Map<String, Object> snapshot(Faq faq, List<String> aliases) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("faq_id", faq.id());
        map.put("series_id", faq.seriesId());
        map.put("status", faq.status());
        map.put("alias_count", aliases.size());
        map.put("revision", faq.revision());
        map.put("question_hash", KbFaqMatcher.sha256Hex(faq.question()));
        map.put("answer_hash", KbFaqMatcher.sha256Hex(faq.answer()));
        map.put("answer_length", faq.answer().length());
        map.put("effective_from", faq.effectiveFrom());
        map.put("effective_to", faq.effectiveTo());
        return map;
    }

    private static FaqStatus parseStatus(String value, FaqStatus fallback, boolean strict) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        FaqStatus parsed = FaqStatus.parse(value, null);
        if (parsed == null) {
            if (strict) {
                throw new PayrollException("FAQ 状态不合法，仅支持 ACTIVE 或 DISABLED");
            }
            return fallback;
        }
        return parsed;
    }

    private String statusFilter(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        return parseStatus(status, null, true).name();
    }

    private static String keywordPattern(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        String escaped =
                keyword.trim()
                        .replace("!", "!!")
                        .replace("%", "!%")
                        .replace("_", "!_");
        return "%" + escaped + "%";
    }

    private static PayrollConflictException revisionConflict(long currentRevision) {
        return new PayrollConflictException(
                "FAQ 已被其他用户修改，请刷新后重试", String.valueOf(currentRevision));
    }
}
