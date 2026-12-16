package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.agent.KbQueryTools;
import io.agentscope.examples.payroll.agent.KbTools;
import io.agentscope.examples.payroll.db.JdbcAdminRepository;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.Department;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.kb.KbConfigModels.ConfigPayload;
import io.agentscope.examples.payroll.kb.KbDtos.ConfigView;
import io.agentscope.examples.payroll.kb.KbDtos.CreateSeriesRequest;
import io.agentscope.examples.payroll.kb.KbDtos.GrantMembersRequest;
import io.agentscope.examples.payroll.kb.KbDtos.MoveDirectoryRequest;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalHit;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalResult;
import io.agentscope.examples.payroll.kb.KbDtos.RetrievalTestRequest;
import io.agentscope.examples.payroll.kb.KbDtos.SaveConfigRequest;
import io.agentscope.examples.payroll.kb.KbDtos.SeriesView;
import io.agentscope.examples.payroll.kb.KbDtos.TaskView;
import io.agentscope.examples.payroll.kb.KbEnums.IndexStrategy;
import io.agentscope.examples.payroll.kb.KbEnums.KbRole;
import io.agentscope.examples.payroll.kb.KbEnums.SubjectType;
import io.agentscope.examples.payroll.service.KbSkillGateway;
import io.agentscope.examples.payroll.support.Permissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 知识库对话工具的服务端分发：沿用页面同一套服务与库级权限，不新开写路径。
 *
 * <p>只读工具要求 {@code kb:read}，新建库要求 {@code kb:create}，其余写操作要求
 * {@code kb:manage}；库内角色仍由各服务自行校验（保存配置/成员为 ADMIN，移动目录为 EDITOR）。
 */
@Service
public class KbSkillService {

    private static final Logger log = LoggerFactory.getLogger(KbSkillService.class);

    private static final int MAX_HIT_CONTENT = 1200;
    private static final int MAX_TOTAL_CONTENT = 6000;
    private static final int MAX_SEARCH_SERIES = 10;

    private static final List<String> READ_TOOLS =
            List.of(
                    KbQueryTools.KB_SEARCH,
                    KbTools.LIST_LIBRARIES,
                    KbTools.GET_LIBRARY,
                    KbTools.GET_CONFIG,
                    KbTools.LIST_DOCUMENTS,
                    KbTools.LIST_TASKS,
                    KbTools.LIST_MEMBERS,
                    KbTools.LIST_DIRECTORIES);

    private static final List<String> TOOLS =
            List.of(
                    KbQueryTools.KB_SEARCH,
                    KbTools.LIST_LIBRARIES,
                    KbTools.GET_LIBRARY,
                    KbTools.GET_CONFIG,
                    KbTools.LIST_DOCUMENTS,
                    KbTools.LIST_TASKS,
                    KbTools.LIST_MEMBERS,
                    KbTools.LIST_DIRECTORIES,
                    KbTools.CREATE_LIBRARY,
                    KbTools.SAVE_CONFIG,
                    KbTools.GRANT_MEMBER,
                    KbTools.REMOVE_MEMBER,
                    KbTools.MOVE_DIRECTORY,
                    KbTools.REBUILD_INDEX);

    private final KbSeriesService seriesService;
    private final KbConfigService configService;
    private final KbDirectoryService directoryService;
    private final KbMemberService memberService;
    private final KbTaskService taskService;
    private final KbDocumentService documentService;
    private final KbPermissionService permissionService;
    private final KbRetrievalService retrievalService;
    private final KbEmbeddingService embeddingService;
    private final KbFaqService faqService;
    private final KbFaqSettings faqSettings;
    private final JdbcAdminRepository adminRepository;
    private final java.util.concurrent.ExecutorService kbSearchExecutor;

    private final int autoMaxSeries;
    private final boolean parallelSearch;
    private final long perSeriesBudgetMs;

    public KbSkillService(
            KbSeriesService seriesService,
            KbConfigService configService,
            KbDirectoryService directoryService,
            KbMemberService memberService,
            KbTaskService taskService,
            KbDocumentService documentService,
            KbPermissionService permissionService,
            KbRetrievalService retrievalService,
            KbEmbeddingService embeddingService,
            KbFaqService faqService,
            KbFaqSettings faqSettings,
            JdbcAdminRepository adminRepository,
            @org.springframework.beans.factory.annotation.Qualifier("kbSearchExecutor")
                    java.util.concurrent.ExecutorService kbSearchExecutor,
            @Value("${payroll.kb.chat.auto-max-series:5}") int autoMaxSeries,
            @Value("${payroll.kb.search.parallel:true}") boolean parallelSearch,
            @Value("${payroll.kb.search.budget-ms:1500}") long perSeriesBudgetMs) {
        this.seriesService = seriesService;
        this.configService = configService;
        this.directoryService = directoryService;
        this.memberService = memberService;
        this.taskService = taskService;
        this.documentService = documentService;
        this.permissionService = permissionService;
        this.retrievalService = retrievalService;
        this.embeddingService = embeddingService;
        this.faqService = faqService;
        this.faqSettings = faqSettings;
        this.adminRepository = adminRepository;
        this.kbSearchExecutor = kbSearchExecutor;
        this.autoMaxSeries = Math.max(1, Math.min(autoMaxSeries, MAX_SEARCH_SERIES));
        this.parallelSearch = parallelSearch;
        this.perSeriesBudgetMs = Math.max(200L, perSeriesBudgetMs);
    }

    public static List<String> toolNames() {
        return TOOLS;
    }

    public static boolean readOnly(String tool) {
        return READ_TOOLS.contains(tool);
    }

    public static String requiredPermission(String tool) {
        if (READ_TOOLS.contains(tool)) {
            return Permissions.KB_READ;
        }
        if (KbTools.CREATE_LIBRARY.equals(tool)) {
            return Permissions.KB_CREATE;
        }
        return Permissions.KB_MANAGE;
    }

    /** 内部接口按用户 ID 还原登录身份；关闭认证时与页面一致使用内置管理员。 */
    public AuthUser resolveUser(long userId) {
        if (userId <= 0) {
            return AuthUser.system();
        }
        return adminRepository
                .findAuthUser(userId)
                .orElseThrow(() -> new PayrollForbiddenException("账号不存在或已停用：" + userId));
    }

    public KbSkillGateway.Check check(AuthUser user, String tool, Map<String, Object> arguments) {
        if (user == null) {
            return KbSkillGateway.Check.denied("知识库操作缺少登录身份");
        }
        String permission;
        try {
            permission = requiredPermission(tool);
            requireTool(tool);
        } catch (PayrollException e) {
            return KbSkillGateway.Check.denied(e.getMessage());
        }
        if (!user.can(permission)) {
            return KbSkillGateway.Check.denied(
                    "当前账号缺少知识库权限：" + Permissions.label(permission));
        }
        try {
            KbRole minimum = minimumRole(tool);
            if (minimum != null) {
                long seriesId = longArg(arguments, "series_id");
                permissionService.require(seriesId, user, minimum);
            }
            return KbSkillGateway.Check.granted();
        } catch (PayrollForbiddenException e) {
            return KbSkillGateway.Check.denied(e.getMessage());
        } catch (PayrollException e) {
            return KbSkillGateway.Check.denied(e.getMessage());
        }
    }

    public Object execute(AuthUser user, String tool, Map<String, Object> arguments) {
        requireTool(tool);
        String permission = requiredPermission(tool);
        if (!user.can(permission)) {
            throw new PayrollForbiddenException(
                    "当前账号缺少知识库权限：" + Permissions.label(permission));
        }
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        return switch (tool) {
            case KbQueryTools.KB_SEARCH -> search(user, args);
            case KbTools.LIST_LIBRARIES ->
                    seriesService.list(
                            user,
                            stringArg(args, "scope"),
                            stringArg(args, "keyword"),
                            null,
                            stringArg(args, "status"),
                            intArg(args, "page", 1),
                            intArg(args, "size", 20));
            case KbTools.GET_LIBRARY -> seriesService.get(longArg(args, "series_id"), user);
            case KbTools.GET_CONFIG -> configService.active(longArg(args, "series_id"), user);
            case KbTools.LIST_DOCUMENTS ->
                    documentService.list(
                            longArg(args, "series_id"),
                            optionalLong(args, "directory_id"),
                            stringArg(args, "status"),
                            stringArg(args, "keyword"),
                            user);
            case KbTools.LIST_TASKS ->
                    taskService.list(
                            longArg(args, "series_id"),
                            stringArg(args, "status"),
                            stringArg(args, "type"),
                            intArg(args, "limit", 50),
                            user);
            case KbTools.LIST_MEMBERS -> memberService.list(longArg(args, "series_id"), user);
            case KbTools.LIST_DIRECTORIES ->
                    directoryService.tree(longArg(args, "series_id"), user);
            case KbTools.CREATE_LIBRARY -> createLibrary(user, args);
            case KbTools.SAVE_CONFIG -> saveConfig(user, args);
            case KbTools.GRANT_MEMBER -> grantMember(user, args);
            case KbTools.REMOVE_MEMBER -> removeMember(user, args);
            case KbTools.MOVE_DIRECTORY -> moveDirectory(user, args);
            case KbTools.REBUILD_INDEX -> rebuildIndex(user, args);
            default -> throw new PayrollException("未知知识库工具：" + tool);
        };
    }

    /**
     * 多库检索：未指定库时自动检索当前用户可读的全部 ACTIVE 库；指定时逐库校验 READER。
     * 单库独立召回后按分数合并、按 chunkId 去重，再截断到 topK。
     * 无权库只回数字 ID，不返回名称与正文；全部无权时直接拒绝。
     *
     * <p>各库在 {@code kbSearchExecutor} 中并行召回，单库预算默认 1.5s；超时、池满或单库异常
     * 只把该库记为降级并返回空结果，问答轮次继续执行，不能因检索把对话打挂。
     */
    private Map<String, Object> search(AuthUser user, Map<String, Object> args) {
        long started = System.currentTimeMillis();
        String query = stringArg(args, "query");
        if (query == null) {
            throw new PayrollException("请输入检索问题");
        }
        if (query.length() > 200) {
            throw new PayrollException("检索问题不能超过 200 个字符");
        }
        boolean narrowed = hasRequestedSeries(args);
        List<Long> seriesIds = narrowed ? searchSeriesIds(args) : autoSeriesIds(user);
        if (seriesIds.isEmpty()) {
            return noLibraryOutcome(query, started);
        }
        int topK =
                Math.max(
                        1,
                        Math.min(
                                KbQueryTools.MAX_TOP_K,
                                intArg(args, "top_k", KbQueryTools.DEFAULT_TOP_K)));
        int perSeriesLimit = (int) Math.ceil((double) topK / seriesIds.size()) + 2;

        // 一次成员关系 + 一次库查询完成权限与状态判定，替掉逐库 get。
        Map<Long, KbModels.Series> readable = seriesService.getAll(seriesIds, user);
        List<Long> denied = new ArrayList<>();
        List<KbModels.Series> targets = new ArrayList<>();
        for (Long seriesId : seriesIds) {
            KbModels.Series series = readable.get(seriesId);
            if (series == null) {
                // 不存在与无权同样处理，避免借检索探测库是否存在。
                denied.add(seriesId);
            } else {
                targets.add(series);
            }
        }
        if (targets.isEmpty()) {
            throw new PayrollForbiddenException("无权检索所选知识库");
        }

        // FAQ 高置信直出：权限解析之后、查询嵌入之前；mode=off 不产生额外查询。
        String faqMatchSource = null;
        String faqResult = null;
        if (!faqSettings.off()) {
            String original = rawArg(args, "original_query");
            String faqInput;
            boolean tooLong = false;
            if (original != null && !original.trim().isEmpty()) {
                faqMatchSource = "ORIGINAL";
                String trimmedOriginal = original.trim();
                if (trimmedOriginal.length() > 500) {
                    tooLong = true;
                    faqInput = null;
                } else {
                    faqInput = trimmedOriginal;
                }
            } else {
                faqMatchSource = "QUERY_FALLBACK";
                faqInput = query;
            }
            if (tooLong) {
                faqService.recordResult("too_long", faqMatchSource, System.nanoTime());
                faqResult = "too_long";
            } else {
                try {
                    KbFaqService.MatchOutcome outcome =
                            faqService.matchWithMetrics(targets, faqInput, faqMatchSource);
                    faqResult = outcome.result();
                    if (faqSettings.on() && outcome.hit()) {
                        return faqOutcome(query, outcome, faqMatchSource, targets, denied, started);
                    }
                } catch (RuntimeException e) {
                    log.warn(
                            "[知识库][FAQ] 匹配异常，回落检索：matchSource={}，error={}",
                            faqMatchSource,
                            e.getClass().getSimpleName());
                    faqResult = "error";
                }
            }
        }

        // 多库检索共用同一次查询嵌入，避免按库重复调用嵌入服务。
        KbEmbeddingService.Embedding queryEmbedding = embeddingService.embedQuery(query);
        List<SeriesOutcome> outcomes =
                parallelSearch
                        ? searchParallel(targets, query, perSeriesLimit, user, queryEmbedding)
                        : targets.stream()
                                .map(
                                        series ->
                                                searchOne(
                                                        series,
                                                        query,
                                                        perSeriesLimit,
                                                        user,
                                                        queryEmbedding))
                                .toList();

        boolean degraded = false;
        boolean readyDocument = false;
        List<LibraryResult> libraries = new ArrayList<>();
        List<Long> degradedSeries = new ArrayList<>();
        for (SeriesOutcome outcome : outcomes) {
            if (outcome.denied()) {
                denied.add(outcome.series().id());
                continue;
            }
            if (outcome.degraded()) {
                degraded = true;
                degradedSeries.add(outcome.series().id());
                continue;
            }
            if (!"NONE".equals(engineOf(outcome.result()))) {
                readyDocument = true;
            }
            libraries.add(
                    new LibraryResult(outcome.series().id(), outcome.series().name(), outcome.result()));
        }

        List<RankedHit> merged = new ArrayList<>();
        for (LibraryResult library : libraries) {
            for (RetrievalHit hit : library.result().hits()) {
                merged.add(new RankedHit(library.seriesId(), hit));
            }
        }
        // 同分按 seriesId、chunkId 升序，合并结果与各库完成顺序无关，保证可回归对比。
        merged.sort(
                Comparator.comparingDouble((RankedHit hit) -> hit.hit().score())
                        .reversed()
                        .thenComparingLong(RankedHit::seriesId)
                        .thenComparingLong(hit -> hit.hit().chunkId()));
        List<RankedHit> selected = new ArrayList<>();
        Set<Long> chunkIds = new LinkedHashSet<>();
        for (RankedHit hit : merged) {
            if (chunkIds.add(hit.hit().chunkId())) {
                selected.add(hit);
            }
            if (selected.size() >= topK) {
                break;
            }
        }

        boolean truncated = false;
        int budget = MAX_TOTAL_CONTENT;
        Map<Long, List<Map<String, Object>>> hitsBySeries = new LinkedHashMap<>();
        for (LibraryResult library : libraries) {
            hitsBySeries.put(library.seriesId(), new ArrayList<>());
        }
        int index = 0;
        int suspiciousCount = 0;
        for (RankedHit ranked : selected) {
            RetrievalHit hit = ranked.hit();
            String content = hit.content();
            int contentLimit = Math.min(MAX_HIT_CONTENT, Math.max(0, budget));
            if (content != null && content.length() > contentLimit) {
                content = content.substring(0, contentLimit);
                truncated = true;
            }
            budget -= content == null ? 0 : content.length();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("chunk_id", hit.chunkId());
            payload.put("chunk_seq", hit.chunkSeq());
            payload.put("document_id", hit.documentId());
            payload.put("document_name", hit.documentName());
            payload.put("document_version", hit.documentVersion());
            payload.put("page_no", hit.pageNo());
            payload.put("title_path", hit.titlePath());
            payload.put("score", hit.score());
            payload.put("relevance", hit.relevance());
            payload.put("version_label", hit.versionLabel());
            payload.put("point_id", "K" + (++index));
            payload.put("routes", hit.routes());
            payload.put("route_ranks", hit.routeRanks());
            payload.put("merged_chunks", hit.mergedChunks());
            payload.put("content", content);
            if (hit.suspicious()) {
                payload.put("suspicious", true);
                suspiciousCount++;
            }
            hitsBySeries.get(ranked.seriesId()).add(payload);
        }

        List<Map<String, Object>> results = new ArrayList<>();
        for (LibraryResult library : libraries) {
            List<Map<String, Object>> hits = hitsBySeries.get(library.seriesId());
            if (hits.isEmpty()) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("series_id", library.seriesId());
            entry.put("series_name", library.seriesName());
            entry.put("hits", hits);
            results.add(entry);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", query);
        if (faqMatchSource != null) {
            data.put("faq_matched", false);
            data.put("match_source", faqMatchSource);
        }
        data.put("results", results);
        data.put("denied_series", denied);
        data.put("truncated", truncated);
        data.put("degraded", degraded);
        data.put(
                "abstained",
                results.isEmpty()
                        && libraries.stream()
                                .anyMatch(
                                        library ->
                                                Boolean.TRUE.equals(
                                                        library.result()
                                                                .diagnostics()
                                                                .get("abstained"))));
        if (results.isEmpty()) {
            boolean topicMissing =
                    libraries.stream()
                            .anyMatch(
                                    library ->
                                            "QUERY_TERM_NOT_IN_CORPUS"
                                                    .equals(
                                                            library.result()
                                                                    .diagnostics()
                                                                    .get("reason")));
            data.put(
                    "reason",
                    degraded
                            ? "RETRIEVAL_DEGRADED"
                            : topicMissing
                                    ? "TOPIC_NOT_COVERED"
                                    : readyDocument ? "BELOW_THRESHOLD" : "NO_READY_DOCUMENT");
        }
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("engine", engines(libraries));
        diagnostics.put("took_ms", System.currentTimeMillis() - started);
        diagnostics.put("scope", narrowed ? "SELECTED" : "ALL");
        diagnostics.put("series_count", seriesIds.size());
        diagnostics.put("parallel", parallelSearch);
        diagnostics.put("suspicious", suspiciousCount);
        if (degraded) {
            diagnostics.put("degraded_series", degradedSeries);
        }
        if (faqMatchSource != null) {
            diagnostics.put("match_source", faqMatchSource);
            diagnostics.put("result", faqResult);
        }
        data.put("diagnostics", diagnostics);
        return data;
    }

    private static Map<String, Object> faqOutcome(
            String query,
            KbFaqService.MatchOutcome outcome,
            String matchSource,
            List<KbModels.Series> targets,
            List<Long> denied,
            long started) {
        KbModels.Faq faq = outcome.faq();
        String seriesName =
                targets.stream()
                        .filter(series -> series.id() == faq.seriesId())
                        .map(KbModels.Series::name)
                        .findFirst()
                        .orElse("");
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("chunk_id", 0);
        hit.put("document_id", 0);
        hit.put("faq_id", faq.id());
        hit.put("source_type", "FAQ");
        hit.put("question", faq.question());
        hit.put("document_name", "常见问题");
        hit.put("title_path", faq.question());
        hit.put("content", faq.answer());
        hit.put("score", outcome.score());
        hit.put("relevance", outcome.score());
        hit.put(
                "routes",
                List.of("fuzzy".equals(outcome.result()) ? "FAQ_FUZZY" : "FAQ_EXACT"));
        hit.put("point_id", "K1");
        Map<String, Object> library = new LinkedHashMap<>();
        library.put("series_id", faq.seriesId());
        library.put("series_name", seriesName);
        library.put("hits", List.of(hit));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", query);
        data.put("faq_matched", true);
        data.put("match_source", matchSource);
        data.put("results", List.of(library));
        data.put("denied_series", new ArrayList<>(denied));
        data.put("truncated", false);
        data.put("degraded", false);
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("engine", "FAQ");
        diagnostics.put("match_type", outcome.matchType());
        diagnostics.put("match_source", matchSource);
        diagnostics.put("faq_id", faq.id());
        diagnostics.put("score", outcome.score());
        diagnostics.put("took_ms", System.currentTimeMillis() - started);
        data.put("diagnostics", diagnostics);
        return data;
    }

    /** 并行召回：各库独立 future，超时或异常只降级该库；池满则整轮降级为空结果。 */
    private List<SeriesOutcome> searchParallel(
            List<KbModels.Series> targets,
            String query,
            int perSeriesLimit,
            AuthUser user,
            KbEmbeddingService.Embedding queryEmbedding) {
        List<java.util.concurrent.CompletableFuture<SeriesOutcome>> futures = new ArrayList<>();
        try {
            for (KbModels.Series series : targets) {
                futures.add(
                        java.util.concurrent.CompletableFuture.supplyAsync(
                                        () ->
                                                searchOne(
                                                        series,
                                                        query,
                                                        perSeriesLimit,
                                                        user,
                                                        queryEmbedding),
                                        kbSearchExecutor)
                                .orTimeout(perSeriesBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .exceptionally(
                                        error -> {
                                            log.warn(
                                                    "[知识库] 单库检索超时或失败，按降级跳过：series={}，原因={}",
                                                    series.id(),
                                                    rootMessage(error));
                                            return SeriesOutcome.degraded(series);
                                        }));
            }
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("[知识库] 检索池已满，本轮全部库降级：count={}", targets.size());
            return targets.stream().map(SeriesOutcome::degraded).toList();
        }
        List<SeriesOutcome> outcomes = new ArrayList<>(futures.size());
        for (java.util.concurrent.CompletableFuture<SeriesOutcome> future : futures) {
            outcomes.add(future.join());
        }
        return outcomes;
    }

    private SeriesOutcome searchOne(
            KbModels.Series series,
            String query,
            int perSeriesLimit,
            AuthUser user,
            KbEmbeddingService.Embedding queryEmbedding) {
        try {
            RetrievalResult result =
                    retrievalService.search(
                            series.id(),
                            new RetrievalTestRequest(query, perSeriesLimit, null, false),
                            user,
                            queryEmbedding);
            return SeriesOutcome.of(series, result);
        } catch (PayrollForbiddenException e) {
            return SeriesOutcome.denied(series);
        } catch (RuntimeException e) {
            log.warn(
                    "[知识库] 单库检索失败，按降级跳过：series={}，原因={}",
                    series.id(),
                    rootMessage(e));
            return SeriesOutcome.degraded(series);
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank()
                ? current.getClass().getSimpleName()
                : message;
    }

    private static boolean hasRequestedSeries(Map<String, Object> args) {
        List<Long> requested = longList(args, "series_ids");
        return requested != null && !requested.isEmpty();
    }

    /** 默认范围：当前用户具备 READER 且状态为 ACTIVE 的库，超出 autoMaxSeries 时截断。 */
    private List<Long> autoSeriesIds(AuthUser user) {
        return seriesService
                .list(user, null, null, null, "ACTIVE", 1, autoMaxSeries)
                .items()
                .stream()
                .map(SeriesView::id)
                .toList();
    }

    /** 默认全库模式下没有任何可检索库：返回空结果与明确原因，由模型告知用户。 */
    private static Map<String, Object> noLibraryOutcome(String query, long started) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", query);
        data.put("results", List.of());
        data.put("denied_series", List.of());
        data.put("truncated", false);
        data.put("reason", "NO_ACCESSIBLE_LIBRARY");
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("engine", "NONE");
        diagnostics.put("took_ms", System.currentTimeMillis() - started);
        diagnostics.put("scope", "ALL");
        diagnostics.put("series_count", 0);
        data.put("diagnostics", diagnostics);
        return data;
    }

    private static List<Long> searchSeriesIds(Map<String, Object> args) {
        List<Long> requested = longList(args, "series_ids");
        if (requested == null || requested.isEmpty()) {
            throw new PayrollException("请指定要检索的知识库");
        }
        LinkedHashSet<Long> distinct = new LinkedHashSet<>();
        for (Long seriesId : requested) {
            if (seriesId == null || seriesId <= 0) {
                throw new PayrollException("知识库 ID 不合法");
            }
            distinct.add(seriesId);
        }
        if (distinct.size() > MAX_SEARCH_SERIES) {
            throw new PayrollException("一次最多检索 " + MAX_SEARCH_SERIES + " 个知识库");
        }
        return new ArrayList<>(distinct);
    }

    private static String engineOf(RetrievalResult result) {
        Object engine = result.diagnostics() == null ? null : result.diagnostics().get("engine");
        return engine == null ? "NONE" : String.valueOf(engine).toUpperCase(Locale.ROOT);
    }

    private static String engines(List<LibraryResult> libraries) {
        LinkedHashSet<String> engines = new LinkedHashSet<>();
        for (LibraryResult library : libraries) {
            String engine = engineOf(library.result());
            if (!"NONE".equals(engine)) {
                engines.add(engine);
            }
        }
        return engines.isEmpty() ? "NONE" : String.join(",", engines);
    }

    private record LibraryResult(long seriesId, String seriesName, RetrievalResult result) {
    }

    private record SeriesOutcome(
            KbModels.Series series, RetrievalResult result, boolean denied, boolean degraded) {
        static SeriesOutcome of(KbModels.Series series, RetrievalResult result) {
            return new SeriesOutcome(series, result, false, false);
        }

        static SeriesOutcome denied(KbModels.Series series) {
            return new SeriesOutcome(series, null, true, false);
        }

        static SeriesOutcome degraded(KbModels.Series series) {
            return new SeriesOutcome(series, null, false, true);
        }
    }

    private record RankedHit(long seriesId, RetrievalHit hit) {
    }

    private SeriesView createLibrary(AuthUser user, Map<String, Object> args) {        ConfigPayload config = new ConfigPayload();
        config.parse = KbConfigModels.defaultParse();
        config.chunk = KbConfigModels.defaultChunk();
        config.retrieval = KbConfigModels.defaultRetrieval();
        Integer topK = optionalInt(args, "retrieval_top_k");
        if (topK != null) {
            config.retrieval.recallTopK = topK;
        }
        Integer chunkMaxTokens = optionalInt(args, "chunk_max_tokens");
        if (chunkMaxTokens != null) {
            config.chunk.common.maxTokens = chunkMaxTokens;
        }
        CreateSeriesRequest request =
                new CreateSeriesRequest(
                        stringArg(args, "name"),
                        departmentId(args),
                        stringArg(args, "description"),
                        enumArg(IndexStrategy.class, args, "index_strategy", IndexStrategy.HYBRID),
                        optionalBoolean(args, "draft"),
                        config);
        return seriesService.create(request, user);
    }

    /** 对话里用户通常只说部门名称；按名称精确匹配，缺失或不唯一时给出可修正的错误。 */
    private Long departmentId(Map<String, Object> args) {
        Long departmentId = optionalLong(args, "department_id");
        if (departmentId != null) {
            return departmentId;
        }
        String name = stringArg(args, "department_name");
        if (name == null) {
            return null;
        }
        List<Department> matches =
                adminRepository.departments(false).stream()
                        .filter(department -> name.equals(department.name()))
                        .toList();
        if (matches.isEmpty()) {
            throw new PayrollException("未找到部门：" + name);
        }
        if (matches.size() > 1) {
            throw new PayrollException("部门名称不唯一，请改用 department_id：" + name);
        }
        return matches.get(0).id();
    }

    private Map<String, Object> saveConfig(AuthUser user, Map<String, Object> args) {
        long seriesId = longArg(args, "series_id");
        ConfigPayload payload = configService.payloadAt(seriesId, null);
        Integer topK = optionalInt(args, "retrieval_top_k");
        if (topK != null) {
            payload.retrieval.recallTopK = topK;
        }
        Integer rerankTopN = optionalInt(args, "rerank_top_n");
        if (rerankTopN != null) {
            payload.retrieval.rerankTopN = rerankTopN;
        }
        Double threshold = optionalDouble(args, "similarity_threshold");
        if (threshold != null) {
            payload.retrieval.similarityThreshold = threshold;
        }
        Integer chunkMaxTokens = optionalInt(args, "chunk_max_tokens");
        if (chunkMaxTokens != null) {
            payload.chunk.common.maxTokens = chunkMaxTokens;
        }
        Integer chunkOverlap = optionalInt(args, "chunk_overlap_tokens");
        if (chunkOverlap != null) {
            payload.chunk.common.overlapTokens = chunkOverlap;
        }
        SaveConfigRequest request =
                new SaveConfigRequest(
                        null,
                        payload.parse,
                        payload.chunk,
                        payload.retrieval,
                        stringArg(args, "change_note"),
                        null);
        ConfigView config = configService.save(seriesId, request, user);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("config", config);
        String rebuildMode = stringArg(args, "rebuild_mode");
        if (rebuildMode != null
                && !rebuildMode.isBlank()
                && !"NONE".equalsIgnoreCase(rebuildMode.trim())) {
            try {
                result.put("rebuildTasks", taskService.rebuild(seriesId, rebuildMode, null, user));
            } catch (RuntimeException e) {
                log.warn(
                        "[知识库] 对话保存配置后重建失败：series={}，mode={}，原因={}",
                        seriesId,
                        rebuildMode,
                        e.getMessage());
                result.put("rebuildError", e.getMessage());
            }
        }
        return result;
    }

    private List<KbDtos.MemberView> grantMember(AuthUser user, Map<String, Object> args) {
        GrantMembersRequest request =
                new GrantMembersRequest(
                        enumArg(SubjectType.class, args, "subject_type", SubjectType.USER),
                        longList(args, "subject_ids"),
                        enumArg(KbRole.class, args, "role", KbRole.READER));
        return memberService.grant(longArg(args, "series_id"), request, user);
    }

    private Map<String, Object> removeMember(AuthUser user, Map<String, Object> args) {
        long seriesId = longArg(args, "series_id");
        long memberId = longArg(args, "member_id");
        memberService.remove(seriesId, memberId, user);
        return Map.of("status", "OK", "series_id", seriesId, "removed_member_id", memberId);
    }

    private KbDtos.DirectoryView moveDirectory(AuthUser user, Map<String, Object> args) {
        MoveDirectoryRequest request =
                new MoveDirectoryRequest(
                        optionalLong(args, "parent_id"), optionalInt(args, "sort_order"));
        return directoryService.move(
                longArg(args, "series_id"), longArg(args, "directory_id"), request, user);
    }

    private List<TaskView> rebuildIndex(AuthUser user, Map<String, Object> args) {
        return taskService.rebuild(
                longArg(args, "series_id"),
                stringArg(args, "mode"),
                longList(args, "document_ids"),
                user);
    }

    /** 库列表、新建库与多库检索只校验全局权限；读工具至少 READER，移动目录 EDITOR，其余写操作 ADMIN。 */
    private static KbRole minimumRole(String tool) {
        if (KbQueryTools.KB_SEARCH.equals(tool)
                || KbTools.LIST_LIBRARIES.equals(tool)
                || KbTools.CREATE_LIBRARY.equals(tool)) {
            return null;
        }
        if (READ_TOOLS.contains(tool)) {
            return KbRole.READER;
        }
        if (KbTools.MOVE_DIRECTORY.equals(tool)) {
            return KbRole.EDITOR;
        }
        return KbRole.ADMIN;
    }

    private static void requireTool(String tool) {
        if (tool == null || !TOOLS.contains(tool)) {
            throw new PayrollException("未知知识库工具：" + tool);
        }
    }

    private static String stringArg(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String rawArg(Map<String, Object> args, String name) {
        Object value = args.get(name);
        return value == null ? null : String.valueOf(value);
    }

    private static long longArg(Map<String, Object> args, String name) {
        Long value = optionalLong(args, name);
        if (value == null || value <= 0) {
            throw new PayrollException("缺少或非法的参数：" + name);
        }
        return value;
    }

    private static Long optionalLong(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new PayrollException("参数 " + name + " 必须是整数：" + value);
        }
    }

    private static int intArg(Map<String, Object> args, String name, int fallback) {
        Integer value = optionalInt(args, name);
        return value == null ? fallback : value;
    }

    private static Integer optionalInt(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new PayrollException("参数 " + name + " 必须是整数：" + value);
        }
    }

    private static Double optionalDouble(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new PayrollException("参数 " + name + " 必须是数字：" + value);
        }
    }

    private static Boolean optionalBoolean(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        return Boolean.parseBoolean(String.valueOf(value).trim());
    }

    private static List<Long> longList(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null) {
            return null;
        }
        List<Long> result = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(parseLong(name, item));
                }
            }
            return result;
        }
        for (String part : String.valueOf(value).split("[,;\\s]+")) {
            if (!part.isBlank()) {
                result.add(parseLong(name, part));
            }
        }
        return result;
    }

    private static long parseLong(String name, Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new PayrollException("参数 " + name + " 包含非法 ID：" + value);
        }
    }

    private static <E extends Enum<E>> E enumArg(
            Class<E> type, Map<String, Object> args, String name, E fallback) {
        String value = stringArg(args, name);
        if (value == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new PayrollException("参数 " + name + " 取值不合法：" + value);
        }
    }
}
