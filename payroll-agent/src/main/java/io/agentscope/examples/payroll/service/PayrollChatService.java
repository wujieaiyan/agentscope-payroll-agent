package io.agentscope.examples.payroll.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.examples.payroll.agent.ActionGuard;
import io.agentscope.examples.payroll.agent.AgentCapabilities;
import io.agentscope.examples.payroll.agent.CitationGuard;
import io.agentscope.examples.payroll.agent.KbChatIntent;
import io.agentscope.examples.payroll.agent.KbCitationCollector;
import io.agentscope.examples.payroll.agent.KbRoutingPolicy;
import io.agentscope.examples.payroll.agent.KbSearchBudget;
import io.agentscope.examples.payroll.agent.KbSearchScope;
import io.agentscope.examples.payroll.agent.PayrollAgentFactory;
import io.agentscope.examples.payroll.agent.RouteIntentClassifier;
import io.agentscope.examples.payroll.agent.SemanticRouteClassifier;
import io.agentscope.examples.payroll.agent.SemanticShadowRecorder;
import io.agentscope.examples.payroll.agent.SkillReadBudget;
import io.agentscope.examples.payroll.agent.ToolSafety;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.examples.payroll.agent.ToolTraceRecorder;
import io.agentscope.examples.payroll.domain.ActionProposal;
import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.domain.AgentRunRecord;
import io.agentscope.examples.payroll.domain.ChatContextSnapshot;
import io.agentscope.examples.payroll.domain.ChatMessage;
import io.agentscope.examples.payroll.domain.ChatRouting;
import io.agentscope.examples.payroll.domain.ChatToolTrace;
import io.agentscope.examples.payroll.domain.Citation;
import io.agentscope.examples.payroll.domain.Employee;
import io.agentscope.examples.payroll.domain.FlowDefinition;
import io.agentscope.examples.payroll.domain.FlowNode;
import io.agentscope.examples.payroll.domain.IdentitySnapshot;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.TraceScope;
import io.agentscope.examples.payroll.support.ToolTraceExtractor;
import io.agentscope.examples.payroll.team.ActiveTeamService;
import io.agentscope.examples.payroll.team.TeamPlan;
import io.agentscope.examples.payroll.memory.AnswerCache;
import io.agentscope.examples.payroll.memory.SemanticCachePolicy;
import io.agentscope.examples.payroll.memory.VectorMemoryService;
import io.agentscope.examples.payroll.profile.ProfileMemory;
import io.agentscope.examples.payroll.repository.ChatContextStore;
import io.agentscope.examples.payroll.router.AgentRouter;
import io.agentscope.examples.payroll.router.KbRoutePlanner;
import io.agentscope.examples.payroll.router.PayrollRouteAdvisor;
import io.agentscope.examples.payroll.router.RouteDecision;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Exceptions;

/**
 * 管理台对话实现：固定编排「计算智能体 → 验证智能体 → 核算智能体」三段流水线。
 *
 * <p>编排放在确定性 Java 代码中而不是交给模型路由，保证每一轮工资核算都会经过独立验证，
 * 且阶段顺序、超时与降级行为可预测。单机管理台只维护一个会话，串行处理请求。
 */
public final class PayrollChatService implements PayrollChat {

    private static final Logger log = LoggerFactory.getLogger(PayrollChatService.class);
    private static final Duration STAGE_TIMEOUT = Duration.ofSeconds(150);
    private static final int MAX_REPEATED_TOOL_CALLS = 3;
    private static final Duration SUMMARY_TIMEOUT = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> CALCULATION_TOOLS =
            Set.of("calculate_payroll", "calculate_department_payroll", "generate_payslip");
    private static final int BATCH_VALIDATION_LIMIT = 3;
    private static final int LOG_PREVIEW_LIMIT = 400;
    /** 默认只回放最近 40 条消息，长会话不再每次全量读历史。 */
    static final int DEFAULT_CONTEXT_WINDOW = 40;
    /** 定义漂移默认策略：保留上下文，仅在路由理由里提示定义已更新。 */
    static final String DEFAULT_DEFINITION_DRIFT = "notice";
    /** 空回复重试时追加的指令：3B 模型偶发直接 EOS，需要显式要求输出正文。 */
    private static final String RETRY_NUDGE =
            "\n\n上一轮没有产生任何可见内容。请直接输出完整的答复正文，"
                    + "不要只输出思考过程、工具调用说明或空内容。";
    /** 小模型会把“应加载技能/应调用工具”当成正文输出，甚至触发技能重试话术。 */
    private static final Pattern PSEUDO_TOOL_CALL = Pattern.compile(
            "(?is)(load_skill_through_path\\s*\\(|\"tool_calls\"\\s*:|<tool_call>|<function_call>"
                    + "|请求使用其他相关技能"
                    + "|由于[^\\n]{0,40}技能[^\\n]{0,20}(?:无法|不能)[^\\n]{0,20}(?:满足|完成))");
    /** 回答中实际使用的材料角标；B2 引用过滤只保留这些序号。 */
    private static final Pattern CITE_MARK = Pattern.compile("\\[(\\d{1,2})\\]");

    private final PayrollEngine engine;
    private final ChatContextStore contextStore;
    private final long sessionId;
    private final long userId;
    private final boolean graphOrchestration;
    private final VectorMemoryService memory;
    private final Supplier<AgentDefinition> activeAgentSupplier;
    private final Supplier<FlowDefinition> activeFlowSupplier;
    private final Supplier<String> activeFlowIdSupplier;
    private final Supplier<List<AgentDefinition>> agentCatalogSupplier;
    private final ActiveTeamService activeTeam;
    private final boolean routingEnabled;
    private final BooleanSupplier actionConfirmEnabled;
    private final int actionProposalTtlMinutes;
    private final Set<String> alwaysConfirmTools;
    private final ToolSafety toolSafety;
    private final AnswerCache answerCache;
    private final AgentRouter router;
    private final KbRoutingPolicy.Options kbPolicy;
    private final RouteIntentClassifier semantic;
    private final SemanticShadowRecorder shadowRecorder;
    private final PayrollRouteAdvisor routeAdvisor;
    private final KbChatSettings kbSettings;
    private final KbContextPrefetcher kbPrefetcher;
    private final int contextWindow;
    /** 绑定智能体的定义漂移策略：notice（保留上下文并提示）/ reset（重置上下文）/ off（不检测）。 */
    private final String definitionDriftMode;
    private final Object lock = new Object();
    private final ToolTraceRecorder traceRecorder = new ToolTraceRecorder();
    private final KbCitationCollector citationCollector = new KbCitationCollector();
    private final KbSearchBudget kbSearchBudget = new KbSearchBudget();
    private final SkillReadBudget skillReadBudget = new SkillReadBudget();
    private final List<ChatToolTrace> collectedTraces = new CopyOnWriteArrayList<>();
    private final List<PayrollChat.StageRun> stageRuns = new CopyOnWriteArrayList<>();
    private final RuntimeContext sessionContext;
    private volatile TraceScope runScope = TraceScope.none();
    private volatile ActionGuard roundGuard;
    /** 本轮启动时解析的模型标识；轮次内连接被切换也不影响本轮。 */
    private volatile String activeTurnModelId = "";
    private PayrollAgentFactory.Team team;
    private ConversationContext context;

    public PayrollChatService(PayrollEngine engine) {
        this(engine, ChatContextStore.noop(), 0L, 0L, false, VectorMemoryService.disabled());
    }

    public PayrollChatService(PayrollEngine engine, ChatContextStore contextStore, long sessionId) {
        this(engine, contextStore, sessionId, 0L, false, VectorMemoryService.disabled());
    }

    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            boolean graphOrchestration) {
        this(
                engine,
                contextStore,
                sessionId,
                0L,
                graphOrchestration,
                VectorMemoryService.disabled());
    }

    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                () -> null);
    }

    /**
     * @param activeAgentSupplier 每轮读取管理员配置的全局核算智能体；返回 null 时使用默认三段流水线
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                () -> null,
                () -> "",
                () -> List.of(),
                ActiveTeamService.disabled());
    }

    /**
     * @param activeFlowSupplier 每轮读取全局默认流程；null 表示未启用流程编排
     * @param activeFlowIdSupplier 读取已配置的默认流程 id，用于区分“未配置”和“配置了但暂不可用”
     * @param agentCatalogSupplier 读取智能体目录，用于校验流程节点引用与执行时解析定义
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                true);
    }

    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                false,
                15,
                ToolSafety.defaults(),
                AnswerCache.disabled());
    }

    /**
     * @param actionConfirmEnabled 写工具是否需要会话内确认；关闭时按旧行为直接执行
     * @param actionProposalTtlMinutes 待确认提案的有效期
     * @param toolSafety 工具读写分类器；null 时使用默认分类
     * @param answerCache 语义/精确回答缓存；默认关闭，仅 AGENT 路径无工具调用时写入
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            boolean actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                AgentRouter.disabled());
    }

    /**
     * @param router 轻量模型路由；null 或未启用时沿用固定静态链路
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            boolean actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                router,
                null);
    }

    /**
     * @param alwaysConfirmTools 无论全局开关如何都必须确认的写工具；null 时使用默认知识库写工具
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            boolean actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router,
            Set<String> alwaysConfirmTools) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                router,
                alwaysConfirmTools,
                KbRoutingPolicy.Options.disabled(),
                null,
                PayrollRouteAdvisor.disabled());
    }

    /**
     * @param kbPolicy L0 知识库路由规则；未配置或关闭时行为与纯关键词一致
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            boolean actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router,
            Set<String> alwaysConfirmTools,
            KbRoutingPolicy.Options kbPolicy) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                router,
                alwaysConfirmTools,
                kbPolicy,
                null,
                PayrollRouteAdvisor.disabled());
    }

    /**
     * @param kbPolicy L0 知识库路由规则；未配置或关闭时行为与纯关键词一致
     * @param semantic L1 语义路由；null 表示未接入，完全退回 L0 + L2
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            boolean actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router,
            Set<String> alwaysConfirmTools,
            KbRoutingPolicy.Options kbPolicy,
            RouteIntentClassifier semantic,
            PayrollRouteAdvisor routeAdvisor) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                router,
                alwaysConfirmTools,
                kbPolicy,
                semantic,
                routeAdvisor,
                KbChatSettings.defaults(),
                null);
    }

    /**
     * @param kbSettings 方案 B 的分阶段开关与材料预算；null 时全部关闭
     * @param kbPrefetcher 执行前知识库预取；null 或未启用时不预取
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            BooleanSupplier actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router,
            Set<String> alwaysConfirmTools,
            KbRoutingPolicy.Options kbPolicy,
            RouteIntentClassifier semantic,
            PayrollRouteAdvisor routeAdvisor,
            KbChatSettings kbSettings,
            KbContextPrefetcher kbPrefetcher) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                router,
                alwaysConfirmTools,
                kbPolicy,
                semantic,
                routeAdvisor,
                kbSettings,
                kbPrefetcher,
                DEFAULT_CONTEXT_WINDOW,
                SemanticShadowRecorder.disabled());
    }

    /**
     * @param contextWindow 历史消息窗口上限；水位之后的最近这么多条参与上下文恢复
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            BooleanSupplier actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router,
            Set<String> alwaysConfirmTools,
            KbRoutingPolicy.Options kbPolicy,
            RouteIntentClassifier semantic,
            PayrollRouteAdvisor routeAdvisor,
            KbChatSettings kbSettings,
            KbContextPrefetcher kbPrefetcher,
            int contextWindow,
            SemanticShadowRecorder shadowRecorder) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                router,
                alwaysConfirmTools,
                kbPolicy,
                semantic,
                routeAdvisor,
                kbSettings,
                kbPrefetcher,
                contextWindow,
                shadowRecorder,
                DEFAULT_DEFINITION_DRIFT);
    }

    /**
     * @param contextWindow 历史消息窗口上限；水位之后的最近这么多条参与上下文恢复
     * @param definitionDriftMode 绑定智能体定义漂移策略：notice / reset / off
     */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            BooleanSupplier actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router,
            Set<String> alwaysConfirmTools,
            KbRoutingPolicy.Options kbPolicy,
            RouteIntentClassifier semantic,
            PayrollRouteAdvisor routeAdvisor,
            KbChatSettings kbSettings,
            KbContextPrefetcher kbPrefetcher,
            int contextWindow,
            SemanticShadowRecorder shadowRecorder,
            String definitionDriftMode) {
        this.engine = engine;
        this.contextStore = contextStore;
        this.sessionId = sessionId;
        this.userId = userId;
        this.graphOrchestration = graphOrchestration;
        this.memory = memory == null ? VectorMemoryService.disabled() : memory;
        this.activeAgentSupplier = activeAgentSupplier;
        this.activeFlowSupplier = activeFlowSupplier;
        this.activeFlowIdSupplier = activeFlowIdSupplier;
        this.agentCatalogSupplier = agentCatalogSupplier;
        this.activeTeam = activeTeam == null ? ActiveTeamService.disabled() : activeTeam;
        this.routingEnabled = routingEnabled;
        this.actionConfirmEnabled =
                actionConfirmEnabled == null ? () -> false : actionConfirmEnabled;
        this.actionProposalTtlMinutes = Math.max(1, actionProposalTtlMinutes);
        this.alwaysConfirmTools = alwaysConfirmTools;
        this.toolSafety = toolSafety == null ? ToolSafety.defaults() : toolSafety;
        this.answerCache = answerCache == null ? AnswerCache.disabled() : answerCache;
        this.router = router == null ? AgentRouter.disabled() : router;
        this.kbPolicy = kbPolicy == null ? KbRoutingPolicy.Options.disabled() : kbPolicy;
        this.semantic = semantic == null ? SemanticRouteClassifier.disabled("未配置") : semantic;
        this.shadowRecorder =
                shadowRecorder == null ? SemanticShadowRecorder.disabled() : shadowRecorder;
        this.routeAdvisor =
                routeAdvisor == null ? PayrollRouteAdvisor.disabled() : routeAdvisor;
        this.kbSettings = kbSettings == null ? KbChatSettings.defaults() : kbSettings;
        this.kbPrefetcher = kbPrefetcher;
        this.contextWindow = Math.max(2, contextWindow);
        this.definitionDriftMode = normalizeDriftMode(definitionDriftMode);
        this.sessionContext =
                RuntimeContext.builder()
                        .userId(String.valueOf(userId))
                        .sessionId(String.valueOf(sessionId))
                        .put(ToolTraceRecorder.class, traceRecorder)
                        .put(KbCitationCollector.class, citationCollector)
                        .put(KbSearchBudget.class, kbSearchBudget)
                        .put(SkillReadBudget.class, skillReadBudget)
                        .build();
        this.context = loadContext(contextStore, sessionId, this.contextWindow);
    }

    /** 固定开关的兼容入口；需要运行期联动时使用 {@link BooleanSupplier} 重载。 */
    public PayrollChatService(
            PayrollEngine engine,
            ChatContextStore contextStore,
            long sessionId,
            long userId,
            boolean graphOrchestration,
            VectorMemoryService memory,
            Supplier<AgentDefinition> activeAgentSupplier,
            Supplier<FlowDefinition> activeFlowSupplier,
            Supplier<String> activeFlowIdSupplier,
            Supplier<List<AgentDefinition>> agentCatalogSupplier,
            ActiveTeamService activeTeam,
            boolean routingEnabled,
            boolean actionConfirmEnabled,
            int actionProposalTtlMinutes,
            ToolSafety toolSafety,
            AnswerCache answerCache,
            AgentRouter router,
            Set<String> alwaysConfirmTools,
            KbRoutingPolicy.Options kbPolicy,
            RouteIntentClassifier semantic,
            PayrollRouteAdvisor routeAdvisor,
            KbChatSettings kbSettings,
            KbContextPrefetcher kbPrefetcher) {
        this(
                engine,
                contextStore,
                sessionId,
                userId,
                graphOrchestration,
                memory,
                activeAgentSupplier,
                activeFlowSupplier,
                activeFlowIdSupplier,
                agentCatalogSupplier,
                activeTeam,
                routingEnabled,
                () -> actionConfirmEnabled,
                actionProposalTtlMinutes,
                toolSafety,
                answerCache,
                router,
                alwaysConfirmTools,
                kbPolicy,
                semantic,
                routeAdvisor,
                kbSettings,
                kbPrefetcher);
    }

    /** 每轮重新读取会话绑定，保证顶部切换知识库后本轮立即生效。 */
    private KbSearchScope kbSearchScope() {
        if (sessionId <= 0 || contextStore == null) {
            return KbSearchScope.unbound();
        }
        try {
            return new KbSearchScope(contextStore.kbSeriesIds(sessionId));
        } catch (RuntimeException e) {
            log.warn(
                    "[知识库] 读取会话绑定失败：sessionId={}，原因={}",
                    sessionId,
                    rootMessage(e));
            return KbSearchScope.unbound();
        }
    }

    /** 上一轮引用查询失败只降级为"无引用"，不能打断本轮回答。 */
    private boolean lastAssistantCitedSafely() {
        if (sessionId <= 0 || contextStore == null) {
            return false;
        }
        try {
            return contextStore.lastAssistantCited(sessionId);
        } catch (RuntimeException e) {
            log.warn(
                    "[知识库] 读取上一轮引用失败：sessionId={}，原因={}",
                    sessionId,
                    rootMessage(e));
            return false;
        }
    }

    @Override
    public Reply chat(String message) {
        String turnModelId = PayrollAgentFactory.modelId();
        Reply reply = run(message, null, ChatStreamListener.NOOP, turnModelId);
        logModelDrift(turnModelId);
        return reply;
    }

    @Override
    public void stream(String message, ChatStreamListener listener) {
        stream(message, null, listener);
    }

    @Override
    public void stream(String message, String attachmentText, ChatStreamListener listener) {
        Objects.requireNonNull(listener, "listener");
        String turnModelId = PayrollAgentFactory.modelId();
        listener.onStart(turnModelId);
        Reply reply = run(message, attachmentText, listener, turnModelId);
        logModelDrift(turnModelId);
        listener.onCitations(reply.citations());
        listener.onDone(reply);
    }

    @Override
    public List<PayrollChat.StageRun> stageRuns() {
        return List.copyOf(stageRuns);
    }

    /**
     * 单轮对话：收集文本与工具名，同时把事件转发给流式监听器。
     *
     * <p>同一时间只允许一轮对话，避免共享的 HarnessAgent 上下文交错。
     */
    private Reply run(String message, String attachmentText, ChatStreamListener listener) {
        return run(message, attachmentText, listener, PayrollAgentFactory.modelId());
    }

    /**
     * @param turnModelId 本轮启动时解析的模型标识：全程使用同一个值，连接中途切换不影响本轮
     */
    private Reply run(
            String message,
            String attachmentText,
            ChatStreamListener listener,
            String turnModelId) {
        if (message == null || message.isBlank()) {
            throw new PayrollException("请输入要咨询的问题");
        }
        ChatStreamListener events = listener == null ? ChatStreamListener.NOOP : listener;
        synchronized (lock) {
            activeTurnModelId = turnModelId;
            String question = message.trim();
            boolean hasAttachments = attachmentText != null && !attachmentText.isBlank();
            long startedAt = System.currentTimeMillis();
            // FR-6/FR-8：身份意图用可信快照确定性作答，不调用模型、不读写缓存、不触发检索；
            // 身份问答也不写入压缩上下文，身份块每轮重新注入，避免被摘要折叠成事实。
            IdentitySnapshot identity = IdentityContext.current();
            Optional<String> identityAnswer = IdentityResponder.answer(question, identity);
            if (identityAnswer.isPresent()) {
                String answer = identityAnswer.get();
                events.onText(answer);
                IdentityMetrics.answerL0(identity.bindingStatus());
                ChatRouting identityRouting =
                        buildRouting(
                                ChatRouting.AGENT,
                                "",
                                "身份问答（L0 确定性，未调用模型）",
                                null,
                                null,
                                null,
                                List.of(),
                                0L,
                                startedAt,
                                List.of("identity"),
                                null);
                log.info(
                        "[身份][L0] 命中身份问答：sessionId={}，userId={}，binding={}，耗时={}ms",
                        sessionId,
                        userId,
                        identity.bindingStatus(),
                        System.currentTimeMillis() - startedAt);
                return new Reply(
                        answer, List.of(), turnModelId, List.of(), null, identityRouting, List.of(), null);
            }
            KbSearchScope kbScope = kbSearchScope();
            boolean payroll = KbChatIntent.isPayroll(question);
            // 未绑定即默认检索全部可读库；L0 只决定是否强制检索，绑定候选不改道。
            boolean lastCited =
                    kbPolicy.enabled()
                            && !payroll
                            && lastAssistantCitedSafely();
            KbRoutingPolicy.Result kbRoute =
                    KbRoutingPolicy.decide(question, kbScope.bound(), lastCited, kbPolicy);
            log.info(
                    "[知识库][路由] policy={}，source={}，bound={}，last_cited={}，action_guard={}，candidate={}，question={}",
                    kbRoute.decision(),
                    kbRoute.source(),
                    kbScope.bound(),
                    lastCited,
                    kbRoute.actionGuard(),
                    kbRoute.decision().candidate(),
                    preview(question, 120));
            sessionContext.put(KbSearchScope.class, kbScope);
            Set<String> tools = Collections.synchronizedSet(new LinkedHashSet<>());
            collectedTraces.clear();
            stageRuns.clear();
            traceRecorder.clear();
            citationCollector.clear();
            // 团队执行在同一轮内嵌套调用 executeDynamicFlow，这里统一清零，保证整轮共享 3 次额度。
            kbSearchBudget.clear();
            skillReadBudget.clear();
            log.info("[多智能体] 开始处理问题：{}", preview(question, 120));

            ResolvedFlow resolvedFlow = resolveActiveFlow();
            // 规格 5.6：流程绑定先解析，非薪酬轮次再问一次路由，need_kb 才能影响流程取舍。
            // 追问/续写要留在上一轮的角色里，否则小模型会把"只为苟活"判给别的专家。
            AgentRouter.Prior prior = resolvedFlow == null ? priorTurn(payroll) : AgentRouter.Prior.none();
            RouteDecision routeDecision =
                    resolvedFlow == null || !payroll ? route(question, payroll, prior) : null;
            SemanticRouteClassifier.Decision semanticDecision =
                    semanticDecision(kbRoute, payroll, question);
            boolean semanticShadow = shadowRecorder.active();
            KbRoutePlanner.Plan kbPlan =
                    KbRoutePlanner.plan(
                            payroll, kbRoute, semanticDecision, semanticShadow, routeDecision);
            if (semanticShadow && semanticDecision != null) {
                shadowRecorder.record(
                        new SemanticShadowRecorder.ShadowEvent(
                                sessionId + ":" + startedAt,
                                question,
                                new SemanticShadowRecorder.L0(
                                        kbRoute.decision().name(), kbRoute.decision().forced()),
                                new SemanticShadowRecorder.Semantic(
                                        semanticDecision.label(),
                                        semanticDecision.score(),
                                        semanticDecision.margin(),
                                        semanticDecision.confident(),
                                        semanticDecision.reasonCode()),
                                new SemanticShadowRecorder.Layer(
                                        routeDecision != null && routeDecision.needKb(),
                                        routeDecision == null ? "" : routeDecision.kbKind(),
                                        routeDecision == null ? "" : routeDecision.kbSource()),
                                new SemanticShadowRecorder.Layer(
                                        kbPlan.need(), kbPlan.kind(), kbPlan.source()),
                                new SemanticShadowRecorder.Env(
                                        semanticDecision.seedFingerprint(),
                                        semanticDecision.modelDigest(),
                                        semanticDecision.thresholdVersion()),
                                semanticDecision.elapsedMs()));
            }
            boolean needKb = kbPlan.need();
            log.info(
                    "[知识库][路由] 合并决策：need_kb={}，kind={}，source={}，semantic={}，question={}",
                    kbPlan.need(),
                    kbPlan.kind(),
                    kbPlan.source(),
                    semanticDecision == null ? "-" : semanticDecision.label(),
                    preview(question, 120));
            if (resolvedFlow != null && !flowUsable(needKb, flowKbCapable(resolvedFlow))) {
                // 规格 6.2：能力过滤取代早期"命中关键词就置空流程"的补丁；丢流程后按
                // 智能体（kb:read）→ 团队（KB 角色）→ PayrollKbAgent 的顺序继续。
                log.info(
                        "[知识库][能力过滤] 流程「{}」不具备 kb:read，need_kb=true 时改选可检索链路",
                        resolvedFlow.flow().name());
                resolvedFlow = null;
            }
            PayrollAgentFactory.Team current = team(resolvedFlow != null);
            String plannedPath =
                    resolvedFlow != null
                            ? ChatRouting.FLOW
                            : !current.pipeline()
                                    ? ChatRouting.AGENT
                                    : graphOrchestration ? ChatRouting.GRAPH : ChatRouting.PIPELINE;
            String routerNote = "";
            String routerSignature = "";
            boolean routerDecided = false;
            boolean kbRerouted = false;
            if (resolvedFlow == null && routeDecision != null) {
                RouteDecision route = routeDecision;
                if (route == null) {
                    // 路由未启用：保持既有静态链路
                } else if (!route.routed()) {
                    routerNote =
                            "智能体路由未生效（" + route.failureReason() + "），沿用默认链路。";
                } else {
                    routerDecided = true;
                    routerSignature = route.signature();
                    routerNote = route.note() + " ";
                    if (RouteDecision.TARGET_AGENT.equals(route.target())) {
                        if (shouldRerouteForKb(kbSettings.executorEnabled(), needKb, route)) {
                            // 显式改道：不允许静默丢弃检索需求。开关关闭时保留旧路径。
                            kbRerouted = true;
                            current = routedTeam(null);
                            plannedPath =
                                    graphOrchestration ? ChatRouting.GRAPH : ChatRouting.PIPELINE;
                            log.info(
                                    "[知识库][路由] 模型选中智能体 {}，但未声明 kb:read，本轮改道 PayrollKbAgent",
                                    route.agent().id());
                        } else {
                            // 方案 B：need_kb 只决定给不给材料，不再更换执行者。
                            current = routedTeam(route.agent());
                            plannedPath = ChatRouting.AGENT;
                        }
                    } else if (RouteDecision.TARGET_TEAM.equals(route.target())) {
                        plannedPath = ChatRouting.TEAM_ACTIVE;
                    } else {
                        current = routedTeam(null);
                        plannedPath =
                                graphOrchestration ? ChatRouting.GRAPH : ChatRouting.PIPELINE;
                    }
                    log.info(
                            "[智能体路由] 本轮目标：{}，生效链路={}，智能体={}，need_kb={}，改道={}",
                            route.target(),
                            plannedPath,
                            current.activeAgent() == null ? "" : current.activeAgent().id(),
                            needKb,
                            kbRerouted);
                }
            }
            // B1：路由器把 need_kb 当成"交给知识库智能体"而退回默认流水线时，
            // 保留管理员配置的执行者，材料由预取注入（B0 的执行者语义延伸）。
            if (keepPreferredExecutorForKb(
                    kbSettings.executorEnabled(),
                    kbSettings.contextEnabled(),
                    needKb,
                    payroll,
                    resolvedFlow != null,
                    routeDecision,
                    kbPlan.kind(),
                    kbPlan.source())) {
                AgentDefinition preferred = preferredActiveAgent();
                if (preferred != null
                        && !PayrollAgentFactory.isPipeline(preferred)
                        && !AgentCapabilities.supportsKbRead(preferred)) {
                    current = routedTeam(preferred);
                    plannedPath = ChatRouting.AGENT;
                    log.info(
                            "[知识库][执行者] need_kb=true 且路由器退回默认流水线，保留已配置智能体 {}，由预取材料作答",
                            preferred.id());
                }
            }
            String persona =
                    resolvedFlow != null
                            ? "flow:" + resolvedFlow.flow().id()
                            : current.activeAgent() == null
                                    ? "pipeline"
                                    : "agent:" + current.activeAgent().id();
            String definitionSignature =
                    persona.startsWith("agent:") && current.activeAgent() != null
                            ? PayrollAgentFactory.agentSignature(current.activeAgent())
                            : null;
            PersonaOutcome personaOutcome = applyPersona(persona, definitionSignature, events);
            String previousPersona = personaOutcome.previous();
            String switchNote =
                    previousPersona == null
                                    || previousPersona.isBlank()
                                    || previousPersona.equals(persona)
                            ? ""
                            : "本轮刚切换角色：" + previousPersona + " → " + persona + "。";
            if (personaOutcome.note() != null && !personaOutcome.note().isBlank()) {
                switchNote = switchNote + personaOutcome.note();
            }
            log.info(
                    "[多智能体] 本轮生效角色：{}（{}）",
                    persona,
                    resolvedFlow != null
                            ? "流程：" + resolvedFlow.flow().name()
                            : current.pipeline()
                                    ? "内置三段流水线"
                                    : "单个智能体");

            // 方案 B（B1）：执行者已确定；need_kb 只决定是否预取材料，具备 kb:read 的智能体自检索。
            KbContextPrefetcher.Result kbContext = KbContextPrefetcher.Result.none();
            boolean kbContextRound = false;
            if (kbSettings.contextEnabled()
                    && needKb
                    && RouteDecision.KB_READ.equals(kbPlan.kind())
                    && !payroll
                    && resolvedFlow == null
                    && ChatRouting.AGENT.equals(plannedPath)
                    && current.activeAgent() != null
                    && !AgentCapabilities.supportsKbRead(current.activeAgent())
                    && !RouteDecision.KB_SOURCE_FORCE.equals(kbPlan.source())
                    && kbPrefetcher != null) {
                kbContextRound = true;
                kbContext =
                        kbPrefetcher.prefetch(
                                question,
                                context.lastQuestion(),
                                kbScope.bound() ? kbScope.seriesIds() : List.of(),
                                userId,
                                KbContextPrefetcher.isCreativeAgent(current.activeAgent()));
            }

            // 画像必须在缓存查找之前读取：画像非空即视为个性化答复，缓存作用域追加用户维度。
            ProfileMemory.Injection profile = ProfileMemory.load(userId, question);
            // 附件内容只进入执行输入，路由、缓存与历史仍按原始问题判断。
            // 预取轮次跳过缓存读写：既不命中无引用的旧答复，也不把带材料的答复存成缓存。
            String cacheScope =
                    ChatRouting.AGENT.equals(plannedPath)
                                    && answerCache.enabled()
                                    && !hasAttachments
                                    && !kbContextRound
                            ? answerCacheScope(
                                    persona, turnModelId(), userId, profile.cacheSuffix())
                            : "";
            if (!cacheScope.isEmpty()) {
                IdentityMetrics.answerCacheScopeUser();
                Optional<AnswerCache.Hit> cached = answerCache.lookup(cacheScope, question);
                if (cached.isPresent()) {
                    String cachedReply = cached.get().answer();
                    events.onText(cachedReply);
                    context.append(question, cachedReply);
                    String label =
                            "semantic".equals(cached.get().type()) ? "语义缓存" : "精确缓存";
                    ChatRouting routing =
                            buildRouting(
                                    ChatRouting.AGENT,
                                    persona,
                                    "本轮命中"
                                            + label
                                            + "（相似度 "
                                            + String.format(Locale.ROOT, "%.3f", cached.get().score())
                                            + "），未调用模型。",
                                    null,
                                    null,
                                    "cache:" + cached.get().type(),
                                    List.of(),
                                    0L,
                                    startedAt,
                                    List.of(),
                                    kbRouting(
                                            kbPlan,
                                            kbScope.bound(),
                                            false,
                                            null,
                                            List.of(),
                                            semanticSnapshot(semanticShadow ? null : semanticDecision)));
                    logRouting(routing);
                    log.info(
                            "[语义缓存] 命中答复：persona={}，类型={}，耗时={}ms",
                            persona,
                            cached.get().type(),
                            System.currentTimeMillis() - startedAt);
                    return new Reply(
                            cachedReply,
                            List.of(),
                            turnModelId(),
                            List.of(),
                            null,
                            routing,
                            List.of(),
                            new PayrollChat.CacheInfo(cached.get().type(), cached.get().score()));
                }
            }
            ActionGuard guard =
                    new ActionGuard(
                            userId,
                            sessionId,
                            plannedPath,
                            actionConfirmEnabled.getAsBoolean(),
                            actionProposalTtlMinutes,
                            toolSafety,
                            events,
                            alwaysConfirmTools);
            roundGuard = guard;
            sessionContext.put(ActionGuard.class, guard);
            try {
                PayrollAgentFactory.WindowBudget windowBudget =
                        PayrollAgentFactory.windowBudget(current.activeAgent());
                context.applyWindowBudget(windowBudget.windowTokens(), windowBudget.numPredict());
                prepareContext(context, events, current.summarizer());
                String memoryBlock = memory.recall(userId, sessionId, question);
                if (!memoryBlock.isBlank()) {
                    log.info("[向量] 已注入历史线索：{} 字", memoryBlock.length());
                }
                // 身份块来自认证快照（每轮重新注入），排在画像之前；没有快照时保持旧链路。
                String prefixBlock =
                        joinBlocks(IdentityResponder.contextBlock(identity), profile.block());
                String calculatorInput =
                        context.augment(
                                AttachmentContext.compose(question, attachmentText),
                                memoryBlock,
                                prefixBlock,
                                kbContext.material(),
                                continuationBlock(previousPersona, persona, payroll));
                // D11=B：团队规划吃 question，执行节点吃 executionInput，两处都要带偏好。
                String planningQuestion =
                        prefixBlock.isBlank() ? question : prefixBlock + "\n\n" + question;

                ActiveTeamService.Attempt teamAttempt = ActiveTeamService.Attempt.skipped();
                // 规格 6.4：不再按“制度类”硬编码绕过团队；仅当当前智能体已具备 kb:read，
                // 或目录里根本不存在具备 kb:read 的智能体（团队必然检索失败）时才绕过。
                boolean kbDirect =
                        needKb
                                && resolvedFlow == null
                                && !current.pipeline()
                                && AgentCapabilities.supportsKbRead(current.activeAgent())
                                && !ChatRouting.TEAM_ACTIVE.equals(plannedPath);
                boolean skipTeamWithoutKb =
                        needKb
                                && resolvedFlow == null
                                && !current.pipeline()
                                && !catalogHasKbReadAgent()
                                && !ChatRouting.TEAM_ACTIVE.equals(plannedPath);
                boolean teamGate =
                        resolvedFlow == null
                                && activeTeam.enabled()
                                && !kbDirect
                                && !skipTeamWithoutKb
                                && (ChatRouting.TEAM_ACTIVE.equals(plannedPath)
                                        || (!routerDecided && current.pipeline())
                                        || (!kbSettings.executorEnabled() && needKb));
                if (teamGate) {
                    teamAttempt =
                            activeTeam.attempt(
                                    this,
                                    userId,
                                    sessionId,
                                    planningQuestion,
                                    calculatorInput,
                                    events,
                                    needKb);
                    if (teamAttempt.succeeded()) {
                        String teamReply = composeReply(teamAttempt.reply(), guard);
                        // 末端节点已实时流出正文时只补尾部差量，避免整段重复推送。
                        String teamRemainder =
                                answerRemainder(teamReply, teamAttempt.streamedText());
                        if (!teamRemainder.isEmpty()) {
                            events.onText(teamRemainder);
                        }
                        context.append(question, teamReply);
                        log.info(
                                "[动态团队] ACTIVE 答复：plan={}，template={}，智能体={}，工具={}，trace={}，耗时={}ms",
                                teamAttempt.planId(),
                                teamAttempt.templateId(),
                                teamAttempt.agentIds(),
                                teamAttempt.tools(),
                                teamAttempt.traces().size(),
                                System.currentTimeMillis() - startedAt);
                        List<Citation> teamCitations = teamAttempt.citations();
                        int teamCitationInvalid =
                                logInvalidCitations(ChatRouting.TEAM_ACTIVE, teamReply, teamCitations);
                        ChatRouting routing =
                                buildRouting(
                                        ChatRouting.TEAM_ACTIVE,
                                        persona,
                                        switchNote
                                                + routerNote
                                                + "本轮由动态团队接管（计划 "
                                                + teamAttempt.planId()
                                                + "）。",
                                        null,
                                        null,
                                        "team|" + teamAttempt.templateId() + routerSuffix(routerSignature),
                                        teamAttempt.agentIds(),
                                        teamAttempt.runId(),
                                        startedAt,
                                        List.of(),
                                        kbRouting(
                                                kbPlan,
                                                kbScope.bound(),
                                                false,
                                                null,
                                                teamCitations,
                                                semanticSnapshot(semanticShadow ? null : semanticDecision),
                                                teamCitationInvalid));
                        logRouting(routing);
                        return new Reply(
                                teamReply,
                                teamAttempt.tools(),
                                turnModelId(),
                                teamAttempt.traces(),
                                teamAttempt.teamReply(),
                                routing,
                                guard.proposals(),
                                null,
                                teamCitations);
                    }
                    if (teamAttempt.recorded()) {
                        clearRoundState();
                    }
                }

                String fromPath = null;
                String fallbackReason = null;
                if (teamAttempt.recorded()) {
                    fromPath = ChatRouting.TEAM_ACTIVE;
                    fallbackReason = teamAttempt.fallbackReason();
                }

                String reply;
                String path;
                String reason;
                String signature;
                List<String> agentIds;
                // 规格 6.2 选择顺序：流程（kb:read）→ 智能体（kb:read）→ 团队（KB 角色）→
                // PayrollKbAgent；到这里流程已过滤，团队也已失败或跳过，只剩当前智能体或兜底。
                HarnessAgent kbAgent = kbAgentFallback(needKb, kbPlan, resolvedFlow, current);
                if (kbAgent != null) {
                    reply = kbAgentReply(calculatorInput, kbAgent, events, tools);
                    path = ChatRouting.AGENT;
                    reason = routerNote + "没有匹配到可检索的流程或团队，本轮由知识库问答智能体检索作答。";
                    signature = "kbagent" + routerSuffix(routerSignature);
                    agentIds = List.of("PayrollKbAgent");
                } else if (resolvedFlow != null) {
                    reply = flowReply(calculatorInput, resolvedFlow, events, tools);
                    path = ChatRouting.FLOW;
                    reason =
                            "本轮由默认流程「"
                                    + resolvedFlow.flow().name()
                                    + "」编排（"
                                    + resolvedFlow.flow().nodes().size()
                                    + " 个节点）。";
                    signature =
                            "flow:"
                                    + resolvedFlow.flow().id()
                                    + "|"
                                    + resolvedFlow.flow().nodes().size();
                    agentIds = flowAgentIds(resolvedFlow);
                } else if (!current.pipeline()) {
                    reply = activeAgentReply(calculatorInput, current, events, tools);
                    path = ChatRouting.AGENT;
                    AgentDefinition agent = current.activeAgent();
                    reason =
                            routerNote
                                    + "本轮由智能体「"
                                    + (agent == null ? "核算智能体" : agent.name())
                                    + "」直接作答。";
                    signature =
                            PayrollAgentFactory.definitionSignature(agent)
                                    + routerSuffix(routerSignature);
                    agentIds = agent == null ? List.of() : List.of(agent.id());
                } else if (graphOrchestration) {
                    reply = graphReply(question, calculatorInput, current, events, tools);
                    path = ChatRouting.GRAPH;
                    reason = routerNote + "本轮由图编排（langgraph4j）驱动三阶段执行。";
                    signature = "graph" + routerSuffix(routerSignature);
                    agentIds = roundAgentIds();
                } else {
                    reply = legacyReply(question, calculatorInput, current, events, tools);
                    path = ChatRouting.PIPELINE;
                    reason = routerNote + "本轮使用内置三段流水线（计算 → 验证 → 核算）。";
                    signature = "pipeline" + routerSuffix(routerSignature);
                    agentIds = roundAgentIds();
                }
                if (fromPath != null) {
                    reason = reason + " 动态团队接管失败，已回退静态链路。";
                }
                reply = composeReply(reply, guard);
                writeAnswerCache(cacheScope, question, path, tools, guard, reply);
                context.append(question, reply);
                log.info(
                        "[多智能体] 完成：总耗时={}ms，工具={}，答复长度={}，上下文=摘要{}轮+最近{}轮",
                        System.currentTimeMillis() - startedAt,
                        tools,
                        reply.length(),
                        context.summarizedTurns(),
                        context.recentTurnCount());
                log.info(
                        "[多智能体] 工具追溯汇总：{} 次调用，金额类 {} 次",
                        collectedTraces.size(),
                        collectedTraces.stream().filter(trace -> !trace.amounts().isEmpty()).count());
                List<Citation> citations = resolveCitations(reply, kbContext);
                int citationInvalid = logInvalidCitations(path, reply, citations);
                ChatRouting routing =
                        buildRouting(
                                path,
                                persona,
                                switchNote + reason,
                                fromPath,
                                fallbackReason,
                                signature,
                                agentIds,
                                0L,
                                startedAt,
                                stageKeys(),
                                kbRouting(
                                        kbPlan,
                                        kbScope.bound(),
                                        kbRerouted && kbAgent != null,
                                        kbContext,
                                        citations,
                                        semanticSnapshot(semanticShadow ? null : semanticDecision),
                                        citationInvalid));
                logRouting(routing);
                return new Reply(
                        reply,
                        List.copyOf(tools),
                        turnModelId(),
                        List.copyOf(collectedTraces),
                        teamAttempt.teamReply(),
                        routing,
                        guard.proposals(),
                        null,
                        citations);
            } finally {
                roundGuard = null;
                sessionContext.put(ActionGuard.class, null);
            }
        }
    }

    /**
     * 只缓存稳定、只读的单智能体问答：无工具调用、无待确认提案、答复长度受限。
     * 流水线、流程与动态团队的编排结果不进入缓存。
     */
    private void writeAnswerCache(
            String scope,
            String question,
            String path,
            Set<String> tools,
            ActionGuard guard,
            String reply) {
        if (scope == null
                || scope.isEmpty()
                || !SemanticCachePolicy.cacheable(
                        path, tools, guard != null && guard.hasProposal(), reply)) {
            return;
        }
        answerCache.store(scope, question, reply);
        log.info("[语义缓存] 已缓存答复：persona 作用域={}，长度={}", scope, reply.length());
    }

    /**
     * 提案后由服务端收尾：保留提案前已流式输出的正文，模型在卡片之后的续写一律丢弃，
     * 避免出现「已执行完成」这类与实际状态不符的说法。
     */
    /**
     * 计算还需补推到回答流的尾部文本。
     *
     * <p>末端节点已实时流出前缀时只发差量，完全一致时不重复发送；若历史推流与最终
     * 答复对不上（例如条件分支改由其他节点作答），退回整段发送，保证内容正确。
     */
    private static String answerRemainder(String reply, String streamed) {
        String full = reply == null ? "" : reply.trim();
        String shown = streamed == null ? "" : streamed.trim();
        if (shown.isEmpty()) {
            return full;
        }
        if (full.equals(shown)) {
            return "";
        }
        if (full.startsWith(shown)) {
            return full.substring(shown.length());
        }
        return full;
    }

    private static String composeReply(String modelText, ActionGuard guard) {
        if (guard == null || !guard.hasProposal()) {
            return modelText == null ? "" : modelText;
        }
        String before = guard.textBeforeProposal();
        String template = guard.finalReplyTemplate();
        return before.isBlank() ? template : before + "\n\n" + template;
    }

    /**
     * 回答缓存作用域：角色 + 模型 + 部门/权限指纹 + 用户维度 + 画像维度。
     *
     * <p>用户维度必须排在指纹之后（FR-12）：同一部门同权限的两个账号仍不能互相命中。
     */
    static String answerCacheScope(
            String persona, String modelId, long userId, String profileSuffix) {
        return "v1|"
                + persona
                + "|"
                + modelId
                + "|"
                + SemanticCacheContext.scope()
                + "|u="
                + userId
                + (profileSuffix == null ? "" : profileSuffix);
    }

    private ChatRouting buildRouting(
            String path,
            String persona,
            String reason,
            String fromPath,
            String fallbackReason,
            String signature,
            List<String> agentIds,
            long teamRunId,
            long startedAt,
            List<String> stages,
            ChatRouting.Kb kb) {
        if (!routingEnabled) {
            return null;
        }
        return new ChatRouting(
                path,
                persona,
                reason,
                fromPath,
                fallbackReason,
                turnModelId(),
                signature,
                agentIds,
                teamRunId,
                System.currentTimeMillis() - startedAt,
                stages,
                kb);
    }

    private static ChatRouting.Kb kbRouting(
            KbRoutePlanner.Plan plan, boolean bound, boolean reroute) {
        return kbRouting(plan, bound, reroute, null, List.of(), null);
    }

    private static ChatRouting.Kb kbRouting(
            KbRoutePlanner.Plan plan,
            boolean bound,
            boolean reroute,
            KbContextPrefetcher.Result prefetched,
            List<Citation> citations) {
        return kbRouting(plan, bound, reroute, prefetched, citations, null);
    }

    private static ChatRouting.Kb kbRouting(
            KbRoutePlanner.Plan plan,
            boolean bound,
            boolean reroute,
            KbContextPrefetcher.Result prefetched,
            List<Citation> citations,
            ChatRouting.Kb.Semantic semantic) {
        return kbRouting(plan, bound, reroute, prefetched, citations, semantic, 0);
    }

    private static ChatRouting.Kb kbRouting(
            KbRoutePlanner.Plan plan,
            boolean bound,
            boolean reroute,
            KbContextPrefetcher.Result prefetched,
            List<Citation> citations,
            ChatRouting.Kb.Semantic semantic,
            int citationInvalid) {
        ChatRouting.Kb.Context context = null;
        if (prefetched != null && prefetched.attempted()) {
            List<Integer> cited =
                    citations == null
                            ? List.of()
                            : citations.stream().map(Citation::index).toList();
            context =
                    new ChatRouting.Kb.Context(
                            true,
                            prefetched.injected(),
                            prefetched.hits(),
                            prefetched.chars(),
                            prefetched.dropped(),
                            prefetched.status(),
                            cited);
        }
        return new ChatRouting.Kb(
                plan.need(),
                plan.kind(),
                plan.source(),
                bound ? "session" : "all",
                reroute,
                context,
                semantic,
                citationInvalid);
    }

    /** 越界引用只做诊断：记指标与路由快照，正文照原样交给前端按已有序号渲染。 */
    private static int logInvalidCitations(
            String path, String reply, List<Citation> citations) {
        List<Integer> invalid = CitationGuard.invalid(reply, citations);
        if (invalid.isEmpty()) {
            return 0;
        }
        log.warn(
                "[知识库] 回答包含越界引用：path={}，无效序号={}，本轮引用={} 条",
                path,
                invalid,
                citations == null ? 0 : citations.size());
        Metrics.globalRegistry
                .counter("payroll.kb.citation.invalid", "path", path == null ? "UNKNOWN" : path)
                .increment(invalid.size());
        return invalid.size();
    }

    private static ChatRouting.Kb.Semantic semanticSnapshot(
            SemanticRouteClassifier.Decision decision) {
        if (decision == null) {
            return null;
        }
        return new ChatRouting.Kb.Semantic(
                decision.source(),
                decision.label(),
                decision.score(),
                decision.margin(),
                decision.confident(),
                decision.reasonCode(),
                decision.seedFingerprint(),
                decision.modelDigest(),
                decision.thresholdVersion());
    }

    /**
     * 回答定稿后的引用：材料包优先；B2 只保留正文真正出现过的角标且不重编号。
     * 采集器与材料包同时非空属于异常，按旧口径保留采集器结果并记 WARN。
     */
    private List<Citation> resolveCitations(String reply, KbContextPrefetcher.Result prefetched) {
        List<Citation> collected = citationCollector.citations();
        List<Citation> injected =
                prefetched != null && prefetched.injected()
                        ? prefetched.citations()
                        : List.of();
        if (injected.isEmpty()) {
            return collected;
        }
        if (!collected.isEmpty()) {
            log.warn(
                    "[知识库][材料] 采集器与材料包同时存在引用（{} / {}），保留采集器结果",
                    collected.size(),
                    injected.size());
            return collected;
        }
        if (!kbSettings.citationFilterEnabled()) {
            return injected;
        }
        List<Citation> filtered = filterCitations(injected, reply);
        log.info(
                "[知识库][材料] 引用过滤：保留 {}/{} 条",
                filtered.size(),
                injected.size());
        return filtered;
    }

    /** B2：只保留正文真正引用过的角标，序号保持注入时的原值，避免来源区与正文错位。 */
    static List<Citation> filterCitations(List<Citation> injected, String reply) {
        if (injected == null || injected.isEmpty()) {
            return List.of();
        }
        Set<Integer> used = new LinkedHashSet<>();
        Matcher matcher = CITE_MARK.matcher(reply == null ? "" : reply);
        while (matcher.find()) {
            used.add(Integer.parseInt(matcher.group(1)));
        }
        if (used.isEmpty()) {
            return List.of();
        }
        return injected.stream().filter(citation -> used.contains(citation.index())).toList();
    }

    /** 方案 B：静态流水线始终可兜底；强制检索时仅当前智能体无 kb:read 才换 KB 智能体。 */
    private HarnessAgent kbAgentFallback(
            boolean needKb,
            KbRoutePlanner.Plan kbPlan,
            ResolvedFlow resolvedFlow,
            PayrollAgentFactory.Team current) {
        if (!needKb || resolvedFlow != null) {
            return null;
        }
        boolean supportsKbRead =
                !current.pipeline() && AgentCapabilities.supportsKbRead(current.activeAgent());
        boolean forced = RouteDecision.KB_SOURCE_FORCE.equals(kbPlan.source());
        return shouldUseKbFallback(
                        kbSettings.executorEnabled(), current.pipeline(), supportsKbRead, forced)
                ? PayrollAgentFactory.sharedKbAgent(engine)
                : null;
    }

    /** 方案 B 的 KB 兜底判据：流水线始终可兜底；强制检索且执行者无 kb:read 时才换 KB 智能体。 */
    static boolean shouldUseKbFallback(
            boolean executorEnabled, boolean pipeline, boolean supportsKbRead, boolean forced) {
        if (!executorEnabled) {
            return pipeline || !supportsKbRead;
        }
        return pipeline || (forced && !supportsKbRead);
    }

    private static void logRouting(ChatRouting routing) {
        if (routing == null) {
            return;
        }
        log.info(
                "[路由] path={}，persona={}，agents={}，teamRunId={}，from={}，fallback={}，stages={}，耗时={}ms",
                routing.path(),
                routing.persona(),
                routing.agentIds(),
                routing.teamRunId(),
                routing.fromPath(),
                routing.fallbackReason(),
                routing.stages(),
                routing.elapsedMs());
    }

    private static List<String> flowAgentIds(ResolvedFlow resolved) {
        return resolved.flow().nodes().stream()
                .filter(node -> FlowNode.TYPE_AGENT.equalsIgnoreCase(node.type()))
                .map(FlowNode::agentId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
    }

    /** 本轮实际参与阶段的智能体（流水线跳过阶段也会记入，按 stageRuns 去重）。 */
    private List<String> roundAgentIds() {
        return stageRuns.stream()
                .map(PayrollChat.StageRun::agentId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
    }

    private List<String> stageKeys() {
        return stageRuns.stream()
                .map(PayrollChat.StageRun::stageKey)
                .filter(key -> key != null && !key.isBlank())
                .distinct()
                .toList();
    }

    /** 动态尝试失败后清空本轮缓冲，避免半套动态阶段混入静态运行的追溯。 */
    private void clearRoundState() {
        collectedTraces.clear();
        stageRuns.clear();
        traceRecorder.clear();
    }

    /** 原有确定性流水线：计算 → 验证 → 核算，阶段顺序写死在代码里。 */
    private String legacyReply(
            String question,
            String calculatorInput,
            PayrollAgentFactory.Team current,
            ChatStreamListener events,
            Set<String> tools) {
        StageResult calculation;
        try {
            calculation =
                    runStage(
                            "calculator",
                            "① 计算智能体：理解诉求并调用核算工具",
                            current.calculator(),
                            calculatorInput,
                            events,
                            false,
                            tools);
        } catch (RuntimeException e) {
            throw chatFailure(e);
        }
        if (calculation.text().isBlank()) {
            throw new PayrollException("计算智能体未返回内容，请重试或检查模型服务状态。");
        }
        log.info(
                "[多智能体] ① 计算完成：耗时={}ms，核算对象={}，输出={}",
                calculation.elapsedMs(),
                calculation.targets().size(),
                preview(calculation.text(), LOG_PREVIEW_LIMIT));

        if (roundGuard != null && roundGuard.hasProposal()) {
            log.info("[多智能体] 已生成待确认操作，跳过后续校验与核算阶段");
            events.onPhase("已生成待确认操作，本轮停止后续核算");
            recordSkippedStage("validator", 0);
            recordSkippedStage("accountant", 0);
            return calculation.text();
        }

        String validation;
        if (calculation.targets().isEmpty()) {
            validation = "本轮未执行工资计算，无需独立校验。";
            events.onAgentStart("validator", "② 验证智能体：本轮无需校验");
            events.onAgentOutput("validator", validation);
            events.onAgentEnd("validator");
            recordSkippedStage("validator", validation.length());
            log.info("[多智能体] ② 跳过验证：本轮没有工资计算对象");
        } else {
            validation = validate(current.validator(), question, calculation, events, tools);
            log.info("[多智能体] ② 验证完成：输出={}", preview(validation, LOG_PREVIEW_LIMIT));
        }

        if (calculation.targets().isEmpty()) {
            // 查询类问题（员工清单/档案/政策/考勤）直接返回计算记录，避免小模型改写出错误的工资结论。
            String reply = calculation.text().trim();
            recordSkippedStage("accountant", reply.length());
            events.onText(reply);
            log.info("[多智能体] ③ 跳过核算汇总：查询类问题直接返回计算记录");
            return reply;
        }

        StageResult accounting;
        try {
            accounting =
                    runStage(
                            "accountant",
                            "③ 核算智能体：汇总计算与验证结论",
                            current.accountant(),
                            accountingInput(question, calculation.text(), validation),
                            events,
                            true,
                            tools);
        } catch (RuntimeException e) {
            throw chatFailure(e);
        }
        String reply = accounting.text().trim();
        if (reply.isBlank()) {
            throw new PayrollException("核算智能体未返回内容，请重试或检查模型服务状态。");
        }
        return reply;
    }

    /** 管理员选择了非计算类智能体：跳过固定流水线，由该智能体直接完成本轮核算并作答。 */
    private String activeAgentReply(
            String input,
            PayrollAgentFactory.Team current,
            ChatStreamListener events,
            Set<String> tools) {
        AgentDefinition agent = current.activeAgent();
        String label = agent == null ? "核算智能体" : "核算智能体：" + agent.name();
        StageResult result;
        try {
            result =
                    runAnswerStage(
                            "active",
                            label,
                            current.calculator(),
                            input,
                            events,
                            tools);
        } catch (RuntimeException e) {
            throw chatFailure(e);
        }
        String reply = result.text().trim();
        if (reply.isBlank()) {
            throw new PayrollException(
                    agent == null
                            ? "核算智能体未返回内容，请重试或检查模型服务状态。"
                            : "智能体「"
                                    + agent.name()
                                    + "」未返回内容，请重试或更换模型（当前 "
                                    + turnModelId()
                                    + "）。");
        }
        return reply;
    }

    /** 制度类问题在没有任何可检索角色时，由只读检索智能体直接作答。 */
    private String kbAgentReply(
            String input, HarnessAgent agent, ChatStreamListener events, Set<String> tools) {
        StageResult result;
        try {
            result =
                    runAnswerStage(
                            "knowledge",
                            "知识库问答智能体",
                            agent,
                            input,
                            events,
                            tools);
        } catch (RuntimeException e) {
            throw chatFailure(e);
        }
        String reply = result.text().trim();
        if (reply.isBlank()) {
            throw new PayrollException("知识库问答智能体未返回内容，请重试或检查模型服务状态。");
        }
        return reply;
    }

    /**
     * 直接作答阶段：模型偶发 0 token 空回复（qwen2.5:3b 会立即 EOS）时追加明确指令重试一次。
     *
     * <p>仅在没有工具调用时重试；有工具调用的空答复可能已产生副作用，重复执行反而危险。
     */
    private StageResult runAnswerStage(
            String stageKey,
            String stageLabel,
            HarnessAgent agent,
            String input,
            ChatStreamListener events,
            Set<String> tools) {
        int recorded = stageRuns.size();
        StageResult result = runStage(stageKey, stageLabel, agent, input, events, true, tools);
        if (!result.text().isBlank() || calledTools(recorded)) {
            return result;
        }
        log.warn("[多智能体][{}] 空回复且未调用工具，追加指令后重试一次", stageKey);
        // 空尝试不留在追溯里，否则阶段列表会出现同名空阶段。
        while (stageRuns.size() > recorded) {
            stageRuns.remove(stageRuns.size() - 1);
        }
        return runStage(stageKey, stageLabel, agent, input + RETRY_NUDGE, events, true, tools);
    }

    /** 从第 fromIndex 条阶段记录起是否发生过工具调用。 */
    private boolean calledTools(int fromIndex) {
        for (int i = Math.min(fromIndex, stageRuns.size()); i < stageRuns.size(); i++) {
            if (stageRuns.get(i).toolCalls() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 读取全局默认流程。
     *
     * <p>未配置默认流程时才允许走既有薪酬链路；一旦配置了流程却无法解析（Nacos 抖动、智能体
     * 未加载、校验失败），必须直接报错，禁止静默回退到薪酬计算智能体，否则自定义角色会话会
     * 收到完全无关的工资回答。
     */
    private ResolvedFlow resolveActiveFlow() {
        if (activeFlowSupplier == null || agentCatalogSupplier == null) {
            return null;
        }
        String configuredId = "";
        if (activeFlowIdSupplier != null) {
            try {
                configuredId = activeFlowIdSupplier.get();
            } catch (RuntimeException e) {
                throw new PayrollException(
                        "读取默认流程配置失败，已阻止回退薪酬链路：" + rootMessage(e), e);
            }
            configuredId = configuredId == null ? "" : configuredId.trim();
        }
        FlowDefinition flow;
        try {
            flow = activeFlowSupplier.get();
        } catch (RuntimeException e) {
            if (!configuredId.isBlank()) {
                throw new PayrollException(
                        "默认流程「" + configuredId + "」暂不可用，已阻止回退薪酬链路："
                                + rootMessage(e),
                        e);
            }
            log.warn("[流程编排] 读取默认流程失败，回退既有链路：{}", rootMessage(e));
            return null;
        }
        if (flow == null) {
            if (!configuredId.isBlank()) {
                throw new PayrollException(
                        "默认流程「" + configuredId
                                + "」暂不可用（流程或智能体未加载），已阻止回退薪酬链路，请稍后重试");
            }
            return null;
        }
        List<AgentDefinition> catalog;
        try {
            catalog = agentCatalogSupplier.get();
        } catch (RuntimeException e) {
            throw new PayrollException(
                    "读取智能体目录失败，已阻止回退薪酬链路：" + rootMessage(e), e);
        }
        Map<String, AgentDefinition> agents = new LinkedHashMap<>();
        for (AgentDefinition agent : catalog) {
            agents.put(agent.id(), agent);
        }
        List<String> errors = FlowValidator.validate(flow, agents);
        if (!errors.isEmpty()) {
            log.warn("[流程编排] 默认流程 {} 校验失败：{}", flow.id(), errors);
            throw new PayrollException(
                    "默认流程「" + flow.name() + "」校验失败，已阻止回退薪酬链路："
                            + String.join("；", errors));
        }
        for (FlowNode node : flow.nodes()) {
            if (!FlowNode.TYPE_AGENT.equalsIgnoreCase(node.type())) {
                continue;
            }
            AgentDefinition agent = agents.get(node.agentId());
            if (agent == null || !AgentDefinition.STATUS_ONLINE.equals(agent.status())) {
                log.warn(
                        "[流程编排] 节点 {} 引用的智能体 {} 不可用",
                        node.id(),
                        node.agentId());
                throw new PayrollException(
                        "默认流程「" + flow.name() + "」节点「" + node.label()
                                + "」引用的智能体不可用，已阻止回退薪酬链路；请检查 Agent 管理或稍后重试");
            }
        }
        log.info(
                "[流程编排] 使用全局默认流程：{}（{}），节点={}，同层并行",
                flow.name(),
                flow.id(),
                flow.nodes().size());
        return new ResolvedFlow(flow, Map.copyOf(agents));
    }

    /**
     * 会话与当前角色绑定：管理员切换默认流程/智能体后，上一角色的对话上下文与向量线索
     * 都不能继续注入，否则情感专家会看到“武杰的工资”这类历史问题并给出串线回答。
     *
     * <p>兼容入口：不参与定义漂移检测（流程/流水线本就无单一智能体定义）。
     */
    String applyPersona(String persona, ChatStreamListener events) {
        return applyPersona(persona, null, events).previous();
    }

    /**
     * 会话与当前角色绑定，并检测绑定智能体的定义漂移。
     *
     * <p>{@code definitionSignature} 为当前生效智能体的运行期签名（含模型版本）；流程/流水线传
     * {@code null}。策略见 {@code payroll.chat.definition-drift}：notice 保留上下文并提示，reset
     * 重置上下文，off 与旧行为一致。返回旧角色与本轮提示，供路由理由回写。
     */
    PersonaOutcome applyPersona(
            String persona, String definitionSignature, ChatStreamListener events) {
        if (sessionId <= 0 || persona == null || persona.isBlank()) {
            return PersonaOutcome.none();
        }
        String previous;
        try {
            previous = contextStore.persona(sessionId);
        } catch (RuntimeException e) {
            log.warn("[会话] 读取角色绑定失败：sessionId={}，原因={}", sessionId, rootMessage(e));
            return PersonaOutcome.none();
        }
        if (persona.equals(previous)) {
            return new PersonaOutcome(null, handleDefinitionDrift(definitionSignature, events));
        }
        if (previous != null && !previous.isBlank()) {
            context = new ConversationContext("", 0);
            persistContext(context);
            memory.onPersonaChanged(userId, sessionId);
            try {
                int canceled = contextStore.cancelPendingActions(sessionId);
                if (canceled > 0) {
                    log.info("[会话] 角色切换作废未确认提案：sessionId={}，数量={}", sessionId, canceled);
                    events.onPhase("检测到智能体切换，已作废未确认的写操作");
                }
            } catch (RuntimeException e) {
                log.warn(
                        "[会话] 作废未确认提案失败：sessionId={}，原因={}",
                        sessionId,
                        rootMessage(e));
            }
            events.onPhase("检测到智能体切换，已隔离上一角色的会话上下文");
            log.info(
                    "[会话] 角色切换：sessionId={}，{} -> {}，已清空会话上下文",
                    sessionId,
                    previous,
                    persona);
        }
        try {
            contextStore.savePersona(sessionId, persona);
        } catch (RuntimeException e) {
            log.warn("[会话] 保存角色绑定失败：sessionId={}，原因={}", sessionId, rootMessage(e));
        }
        recordDefinitionSignature(definitionSignature);
        return new PersonaOutcome(previous, "");
    }

    /**
     * 同一会话绑定未变但智能体定义已变：按策略处理。首次记录签名不算漂移，只在签名真正
     * 变化时写库，避免每轮重复写入。返回本轮需要写入路由理由的提示。
     */
    private String handleDefinitionDrift(String signature, ChatStreamListener events) {
        if (signature == null || signature.isBlank() || "off".equals(definitionDriftMode)) {
            return "";
        }
        String stored;
        try {
            stored = contextStore.agentDefinitionSig(sessionId);
        } catch (RuntimeException e) {
            log.warn("[会话] 读取定义签名失败：sessionId={}，原因={}", sessionId, rootMessage(e));
            return "";
        }
        if (stored == null || stored.isBlank()) {
            recordDefinitionSignature(signature);
            return "";
        }
        if (stored.equals(signature)) {
            return "";
        }
        Metrics.globalRegistry
                .counter("payroll.agent.definition.drift", "mode", definitionDriftMode)
                .increment();
        if ("reset".equals(definitionDriftMode)) {
            context = new ConversationContext("", 0);
            persistContext(context);
            memory.onPersonaChanged(userId, sessionId);
            try {
                int canceled = contextStore.cancelPendingActions(sessionId);
                if (canceled > 0) {
                    events.onPhase("检测到智能体定义变更，已作废未确认的写操作");
                }
            } catch (RuntimeException e) {
                log.warn(
                        "[会话] 作废未确认提案失败：sessionId={}，原因={}",
                        sessionId,
                        rootMessage(e));
            }
            events.onPhase("检测到智能体定义变更，已重置会话上下文");
            log.info(
                    "[会话] 智能体定义漂移：sessionId={}，模式=reset，已重置会话上下文",
                    sessionId);
            recordDefinitionSignature(signature);
            return "检测到智能体定义已更新，已重置会话上下文；";
        }
        // notice：保留上下文，仅提示本轮已按新定义作答。
        events.onPhase("检测到智能体定义已更新，本轮按新定义作答");
        log.info("[会话] 智能体定义漂移：sessionId={}，模式=notice，保留会话上下文", sessionId);
        recordDefinitionSignature(signature);
        return "检测到智能体定义已更新，本轮已按新定义作答；";
    }

    private void recordDefinitionSignature(String signature) {
        String value = signature == null ? "" : signature;
        try {
            String stored = contextStore.agentDefinitionSig(sessionId);
            if (!value.equals(stored == null ? "" : stored)) {
                contextStore.saveAgentDefinitionSig(sessionId, value);
            }
        } catch (RuntimeException e) {
            log.warn("[会话] 保存定义签名失败：sessionId={}，原因={}", sessionId, rootMessage(e));
        }
    }

    private static String normalizeDriftMode(String mode) {
        String value = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "off", "notice", "reset" -> value;
            default -> DEFAULT_DEFINITION_DRIFT;
        };
    }

    /** 角色绑定的返回：旧角色（用于切换提示）与本轮定义漂移提示。 */
    record PersonaOutcome(String previous, String note) {
        static PersonaOutcome none() {
            return new PersonaOutcome(null, "");
        }
    }

    /**
     * 上一轮执行者与问答：仅在角色绑定为单智能体且本轮非薪酬时提供，
     * 让路由把追问、续写留在同一角色；薪酬问题继续走核算链路。
     */
    private AgentRouter.Prior priorTurn(boolean payroll) {
        if (payroll || context == null || context.isEmpty() || sessionId <= 0 || contextStore == null) {
            return AgentRouter.Prior.none();
        }
        String previous;
        try {
            previous = contextStore.persona(sessionId);
        } catch (RuntimeException e) {
            log.warn("[智能体路由] 读取上一轮角色失败，按无延续处理：{}", rootMessage(e));
            return AgentRouter.Prior.none();
        }
        if (previous == null || !previous.startsWith("agent:")) {
            return AgentRouter.Prior.none();
        }
        String agentId = previous.substring("agent:".length()).trim();
        if (agentId.isEmpty()) {
            return AgentRouter.Prior.none();
        }
        return new AgentRouter.Prior(agentId, context.lastQuestion(), context.lastAnswer());
    }

    /** 同一智能体被追问或改稿时，把上一轮答复作为续写依据注入执行输入。 */
    private String continuationBlock(String previousPersona, String persona, boolean payroll) {
        if (payroll
                || previousPersona == null
                || !previousPersona.equals(persona)
                || !persona.startsWith("agent:")) {
            return "";
        }
        return ConversationContext.continuationBlock(context.lastAnswer());
    }

    /** 按顺序拼接非空提示词块；两侧都为空时返回空串，调用方据此保持旧链路。 */
    private static String joinBlocks(String first, String second) {
        String left = first == null ? "" : first.trim();
        String right = second == null ? "" : second.trim();
        if (left.isEmpty()) {
            return right;
        }
        return right.isEmpty() ? left : left + "\n\n" + right;
    }

    private String flowReply(
            String baseInput,
            ResolvedFlow resolved,
            ChatStreamListener events,
            Set<String> tools) {
        ChatStreamListener synchronizedEvents = new SynchronizedChatStreamListener(events);
        AgentFlowExecutor.Outcome outcome;
        try {
            outcome =
                    AgentFlowExecutor.execute(
                            resolved.flow(),
                            baseInput,
                            synchronizedEvents,
                            (node, input, listener, answerStream) ->
                                    executeFlowNode(
                                            node,
                                            resolved.agents().get(node.agentId()),
                                            input,
                                            listener,
                                            tools,
                                            answerStream));
        } catch (RuntimeException e) {
            throw chatFailure(e);
        }
        String reply = outcome.reply().trim();
        if (reply.isBlank()) {
            String nodes = outcome.nodeResults().entrySet().stream()
                    .filter(entry -> !entry.getValue().text().isBlank())
                    .map(Map.Entry::getKey)
                    .collect(Collectors.joining("、"));
            log.error(
                    "[流程编排] 流程 {} 未产生答复：执行节点={}，有输出节点={}",
                    resolved.flow().id(),
                    outcome.nodeResults().keySet(),
                    nodes);
            throw new PayrollException(
                    "流程「" + resolved.flow().name() + "」执行完成但没有产生答复内容"
                            + (nodes.isBlank() ? "" : "（有输出的节点：" + nodes + "）")
                            + "，请检查智能体节点输出或模型服务");
        }
        // 末端智能体已实时流出正文时只补尾部差量，避免整段重复推送。
        String remainder = answerRemainder(reply, outcome.streamedText());
        if (!remainder.isEmpty()) {
            events.onText(remainder);
        }
        log.info(
                "[流程编排] 最终答复：流程={}，有效节点={}，核算对象={}",
                resolved.flow().id(),
                outcome.nodeResults().size(),
                outcome.targets().size());
        return reply;
    }

    /** 每个节点使用独立的调用上下文与追溯记录器；智能体实例按定义复用。 */
    private AgentFlowExecutor.NodeResult executeFlowNode(
            FlowNode node,
            AgentDefinition agent,
            String input,
            ChatStreamListener listener,
            Set<String> allTools,
            boolean answerStream) {
        return executeFlowNode(
                node, agent, input, listener, allTools, roleOf(node.id()), answerStream);
    }

    private AgentFlowExecutor.NodeResult executeFlowNode(
            FlowNode node,
            AgentDefinition agent,
            String input,
            ChatStreamListener listener,
            Set<String> allTools,
            String role,
            boolean answerStream) {
        if (agent == null) {
            throw new PayrollException("流程节点引用的智能体不存在：" + node.agentId());
        }
        String label = node.label();
        ToolTraceRecorder recorder = new ToolTraceRecorder();
        boolean kbSearch = PayrollAgentFactory.kbSearchNode(role, agent);
        KbSearchScope kbScope = sessionContext.get(KbSearchScope.class);
        RuntimeContext.Builder nodeContextBuilder =
                RuntimeContext.builder()
                        .userId(String.valueOf(userId))
                        .sessionId(sessionId + ":" + node.id())
                        .put(ToolTraceRecorder.class, recorder)
                        .put(KbCitationCollector.class, citationCollector)
                        .put(KbSearchBudget.class, kbSearchBudget)
                        .put(SkillReadBudget.class, skillReadBudget)
                        .put(
                                TraceScope.class,
                                new TraceScope(
                                        runScope.runId(),
                                        runScope.planId(),
                                        node.id(),
                                        node.agentId(),
                                        role,
                                        runScope.mode(),
                                        node.id()));
        if (kbScope != null) {
            nodeContextBuilder.put(KbSearchScope.class, kbScope);
        }
        ActionGuard guard = roundGuard;
        if (guard != null) {
            nodeContextBuilder.put(ActionGuard.class, guard);
        }
        RuntimeContext nodeContext = nodeContextBuilder.build();
        PayrollAgentFactory.NodeAgent runtime =
                PayrollAgentFactory.sharedFlowNodeAgent(engine, agent, kbSearch);
        try {
            StageResult result =
                    runStage(
                            node.id(),
                            label,
                            runtime.agent(),
                            input,
                            listener,
                            answerStream,
                            allTools,
                            recorder,
                            nodeContext);
            return new AgentFlowExecutor.NodeResult(
                    result.text(), result.targets(), result.toolError());
        } catch (PayrollException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new PayrollException(
                    "流程节点「" + label + "」执行失败：" + rootMessage(e), e);
        } finally {
            runtime.agent().clearContext(nodeContext);
        }
    }

    /** POC：由 langgraph4j 决定阶段流转，节点内部仍复用 HarnessAgent 与工具。 */
    private String graphReply(
            String question,
            String calculatorInput,
            PayrollAgentFactory.Team current,
            ChatStreamListener events,
            Set<String> tools) {
        try {
            return GraphPayrollOrchestrator.execute(
                            this::runStage,
                            this::validate,
                            current,
                            question,
                            calculatorInput,
                            events,
                            tools)
                    .reply();
        } catch (RuntimeException e) {
            throw chatFailure(e);
        }
    }

    private String validate(
            HarnessAgent validator,
            String question,
            StageResult calculation,
            ChatStreamListener listener,
            Set<String> tools) {
        try {
            StageResult validation =
                    runStage(
                            "validator",
                            "② 验证智能体：独立复核勾稽关系",
                            validator,
                            validationInput(question, calculation.text(), calculation.targets()),
                            listener,
                            false,
                            tools);
            if (validation.text().isBlank()) {
                return "验证智能体未返回内容，本轮未完成独立验证。";
            }
            return validation.text();
        } catch (RuntimeException e) {
            log.error("[多智能体] ② 验证智能体执行失败，降级为未验证", e);
            return "验证智能体执行失败：" + rootMessage(e) + "。本轮未完成独立验证。";
        }
    }

    private StageResult runStage(
            String stageKey,
            String stageLabel,
            HarnessAgent agent,
            String input,
            ChatStreamListener listener,
            boolean answerStage,
            Set<String> allTools) {
        sessionContext.put(TraceScope.class, stageScope(stageKey));
        return runStage(
                stageKey,
                stageLabel,
                agent,
                input,
                listener,
                answerStage,
                allTools,
                traceRecorder,
                sessionContext);
    }

    /** 本轮团队运行坐标；P0-3 在创建静态运行后注入，未启用时保持 none。 */
    public void useRunScope(TraceScope scope) {
        this.runScope = scope == null ? TraceScope.none() : scope;
    }

    /**
     * 影子模式执行动态计划：复用现有 DAG 执行器与节点级上下文，但不写会话上下文、
     * 不向用户推送事件，返回阶段与工具追溯供落库。
     *
     * <p>调用方必须为本次运行使用独立的服务实例，避免与用户主链路共享阶段列表。
     */
    public DynamicFlowResult executeDynamicFlow(
            TeamPlan plan,
            FlowDefinition flow,
            Map<String, AgentDefinition> agents,
            String input,
            TraceScope scope) {
        return executeDynamicFlow(plan, flow, agents, input, scope, ChatStreamListener.NOOP);
    }

    /** 同 {@link #executeDynamicFlow}，但把节点进度与文本转发给 ACTIVE 模式的 SSE 监听器。 */
    public DynamicFlowResult executeDynamicFlow(
            TeamPlan plan,
            FlowDefinition flow,
            Map<String, AgentDefinition> agents,
            String input,
            TraceScope scope,
            ChatStreamListener listener) {
        if (flow == null) {
            throw new PayrollException("动态流程不能为空");
        }
        synchronized (lock) {
            collectedTraces.clear();
            stageRuns.clear();
            traceRecorder.clear();
            citationCollector.clear();
            TraceScope previous = runScope;
            useRunScope(scope);
            Set<String> tools = Collections.synchronizedSet(new LinkedHashSet<>());
            Map<String, String> roles = new LinkedHashMap<>();
            if (plan != null) {
                for (TeamPlan.PlanNode node : plan.agentNodes()) {
                    roles.put(node.id(), node.role());
                }
            }
            try {
                AgentFlowExecutor.Outcome outcome =
                        AgentFlowExecutor.execute(
                                flow,
                                input,
                                listener == null ? ChatStreamListener.NOOP : listener,
                                (node, nodeInput, nodeListener, answerStream) ->
                                        executeFlowNode(
                                                node,
                                                agents.get(node.agentId()),
                                                nodeInput,
                                                nodeListener,
                                                tools,
                                                roles.getOrDefault(node.id(), roleOf(node.id())),
                                                answerStream));
                return new DynamicFlowResult(
                        outcome.reply() == null ? "" : outcome.reply().trim(),
                        outcome.targets(),
                        List.copyOf(stageRuns),
                        List.copyOf(collectedTraces),
                        List.copyOf(tools),
                        outcome.nodeResults(),
                        outcome.streamedText(),
                        citationCollector.citations());
            } finally {
                useRunScope(previous);
            }
        }
    }

    private TraceScope stageScope(String stageKey) {
        return new TraceScope(
                runScope.runId(),
                runScope.planId(),
                stageKey,
                builtInAgentId(stageKey),
                roleOf(stageKey),
                runScope.mode(),
                stageKey);
    }

    private static String roleOf(String stageKey) {
        if (stageKey == null) {
            return "AGENT";
        }
        return switch (stageKey) {
            case "calculator" -> "CALCULATOR";
            case "validator" -> "VALIDATOR";
            case "accountant" -> "ACCOUNTANT";
            default -> stageKey.toUpperCase(Locale.ROOT);
        };
    }

    /**
     * 流程能力过滤（规格 6.2）：显式声明优先，未声明时任一节点具备 kb:read 即视为具备，
     * 替代早期"命中关键词就把流程置空"的硬编码补丁。
     */
    private static boolean flowKbCapable(ResolvedFlow resolved) {
        return resolved != null && AgentCapabilities.flowSupportsKbRead(resolved.flow(), resolved.agents());
    }

    /** 团队能否检索取决于候选里是否存在具备 kb:read 的智能体（团队按 KB_CONFIG 模板选人）。 */
    private boolean catalogHasKbReadAgent() {
        if (agentCatalogSupplier == null) {
            return false;
        }
        try {
            return AgentRouter.candidates(agentCatalogSupplier.get()).stream()
                    .anyMatch(AgentCapabilities::supportsKbRead);
        } catch (RuntimeException e) {
            log.warn("[知识库][路由] 读取候选失败，按无可检索智能体处理：{}", rootMessage(e));
            return false;
        }
    }

    private static String builtInAgentId(String stageKey) {
        return switch (stageKey == null ? "" : stageKey) {
            case "calculator" -> "PayrollCalculatorAgent";
            case "validator" -> "PayrollValidatorAgent";
            case "accountant" -> "PayrollAccountantAgent";
            default -> stageKey;
        };
    }

    /**
     * 运行一个智能体阶段，把事件转发给监听器。
     *
     * @param answerStage true 表示该阶段文本是最终答复（推送到 text 事件），否则推送到 agent_text
     * @param recorder 该阶段专用追溯记录器；流程并行节点各自持有一个，避免结果串线
     * @param callContext 本次调用的会话上下文；共享智能体依赖它隔离历史与工具状态
     */
    private StageResult runStage(
            String stageKey,
            String stageLabel,
            HarnessAgent agent,
            String input,
            ChatStreamListener listener,
            boolean answerStage,
            Set<String> allTools,
            ToolTraceRecorder recorder,
            RuntimeContext callContext) {
        listener.onAgentStart(stageKey, stageLabel);
        long startedAt = System.currentTimeMillis();
        callContext.put(ToolTraceRecorder.class, recorder);
        clearHistory(agent, callContext, stageKey);
        log.info("[多智能体][{}] 阶段开始：{}", stageKey, stageLabel);
        log.debug("[多智能体][{}] 输入：\n{}", stageKey, input);

        StringBuilder streamed = new StringBuilder();
        String[] finalText = {null};
        Map<String, StringBuilder> argsByCall = new LinkedHashMap<>();
        List<CalcTarget> targets = new ArrayList<>();
        Set<String> stageTools = new LinkedHashSet<>();
        int[] toolCalls = {0};
        boolean[] toolError = {false};
        String[] lastToolSignature = {null};
        int[] repeatedToolCalls = {0};

        try {
            agent.streamEvents(new UserMessage(input), callContext)
                    .doOnNext(
                            event -> {
                                if (event instanceof ToolCallStartEvent call) {
                                    toolCalls[0]++;
                                    allTools.add(call.getToolCallName());
                                    stageTools.add(call.getToolCallName());
                                    argsByCall.putIfAbsent(
                                            call.getToolCallId(), new StringBuilder());
                                    listener.onToolStart(
                                            call.getToolCallId(), call.getToolCallName());
                                    log.info(
                                            "[多智能体][{}] 调用工具：{}",
                                            stageKey,
                                            call.getToolCallName());
                                } else if (event instanceof ToolCallDeltaEvent delta) {
                                    StringBuilder args =
                                            argsByCall.computeIfAbsent(
                                                    delta.getToolCallId(),
                                                    key -> new StringBuilder());
                                    if (delta.getDelta() != null) {
                                        args.append(delta.getDelta());
                                    }
                                    listener.onToolArgs(
                                            delta.getToolCallId(), delta.getDelta());
                                } else if (event instanceof ToolResultEndEvent result) {
                                    String args = argsOf(argsByCall, result.getToolCallId());
                                    String signature = result.getToolCallName() + "|" + args;
                                    if (signature.equals(lastToolSignature[0])) {
                                        repeatedToolCalls[0]++;
                                    } else {
                                        lastToolSignature[0] = signature;
                                        repeatedToolCalls[0] = 1;
                                    }
                                    if (repeatedToolCalls[0] >= MAX_REPEATED_TOOL_CALLS) {
                                        log.error(
                                                "[多智能体][{}] 检测到重复工具调用，中止阶段：{}，参数={}",
                                                stageKey,
                                                result.getToolCallName(),
                                                preview(args, 200));
                                        throw new PayrollException(
                                                "智能体连续 "
                                                        + repeatedToolCalls[0]
                                                        + " 次以相同参数调用 "
                                                        + result.getToolCallName()
                                                        + "，已中止本轮；请重试或更换模型");
                                    }
                                    collectTargets(result.getToolCallName(), args, targets);
                                    if (!"SUCCESS".equals(result.getState().name())) {
                                        toolError[0] = true;
                                    }
                                    ChatToolTrace trace =
                                            traceOf(
                                                    recorder,
                                                    stageKey,
                                                    result,
                                                    args,
                                                    callContext);
                                    collectedTraces.add(trace);
                                    log.info(
                                            "[多智能体][{}] 工具结束：{}，state={}，耗时={}ms，参数={}，金额={}，员工={}，期间={}",
                                            stageKey,
                                            result.getToolCallName(),
                                            result.getState(),
                                            trace.durationMs(),
                                            preview(args, 300),
                                            trace.amounts(),
                                            trace.employees(),
                                            trace.period());
                                    listener.onToolResult(
                                            result.getToolCallId(),
                                            result.getToolCallName(),
                                            result.getState().name(),
                                            trace);
                                } else if (event instanceof TextBlockDeltaEvent delta) {
                                    streamed.append(delta.getDelta());
                                    if (answerStage) {
                                        ActionGuard guard =
                                                callContext.get(ActionGuard.class);
                                        // 提案后的模型续写不展示，终稿由服务端组装
                                        if (guard == null || !guard.hasProposal()) {
                                            if (guard != null) {
                                                guard.observeText(delta.getDelta());
                                            }
                                            listener.onText(delta.getDelta());
                                        }
                                    } else {
                                        listener.onAgentOutput(stageKey, delta.getDelta());
                                    }
                                } else if (event instanceof ThinkingBlockDeltaEvent delta) {
                                    listener.onThinking(delta.getDelta());
                                } else if (event instanceof AgentResultEvent result
                                        && result.getResult() != null) {
                                    finalText[0] = result.getResult().getTextContent();
                                } else if (event instanceof ExceedMaxItersEvent) {
                                    listener.onPhase(stageLabel + " · 已达到最大工具调用轮次");
                                    log.warn("[多智能体][{}] 达到最大工具调用轮次", stageKey);
                                }
                            })
                    .timeout(STAGE_TIMEOUT)
                    .blockLast();
        } catch (RuntimeException e) {
            boolean timeout = Exceptions.unwrap(e) instanceof TimeoutException;
            recordStage(
                    stageKey,
                    timeout ? AgentRunRecord.STATUS_TIMEOUT : AgentRunRecord.STATUS_FAILED,
                    toolCalls[0],
                    toolError[0] ? 1 : 0,
                    validationPassed(stageKey, toolError[0]),
                    streamed.length(),
                    System.currentTimeMillis() - startedAt,
                    timeout
                            ? "阶段超过 " + STAGE_TIMEOUT.toSeconds() + " 秒未完成"
                            : rootMessage(e),
                    callContext);
            if (timeout) {
                throw new PayrollException(
                        "智能体阶段超过 "
                                + STAGE_TIMEOUT.toSeconds()
                                + " 秒未完成，已中止；模型可能陷入重复生成或工具循环，请重试或更换模型",
                        e);
            }
            throw e;
        } finally {
            log.info(
                    "[多智能体][{}] 阶段结束：耗时={}ms，工具={}",
                    stageKey,
                    System.currentTimeMillis() - startedAt,
                    stageTools);
            listener.onAgentEnd(stageKey);
            recorder.clear();
        }

        String text =
                finalText[0] != null && !finalText[0].isBlank()
                        ? finalText[0].trim()
                        : streamed.toString().trim();
        if (streamed.length() == 0 && !text.isBlank()) {
            ActionGuard guard = callContext.get(ActionGuard.class);
            if (answerStage) {
                if (guard == null || !guard.hasProposal()) {
                    listener.onText(text);
                }
            } else {
                listener.onAgentOutput(stageKey, text);
            }
        }
        log.debug("[多智能体][{}] 输出：\n{}", stageKey, text);
        long elapsedMs = System.currentTimeMillis() - startedAt;
        if (text.isBlank()) {
            log.error(
                    "[多智能体][{}] 模型未返回文本：工具调用={}，流式字数={}，最终事件文本={}",
                    stageKey,
                    toolCalls[0],
                    streamed.length(),
                    finalText[0] == null ? "null" : finalText[0].length() + "字");
        }
        boolean pseudoToolCall = toolCalls[0] == 0 && PSEUDO_TOOL_CALL.matcher(text).find();
        if (pseudoToolCall) {
            log.error(
                    "[多智能体][{}] 输出疑似伪工具调用/技能重试文本：{}",
                    stageKey,
                    preview(text, 300));
        }
        String stageError =
                text.isBlank()
                        ? "模型未返回文本（工具调用 " + toolCalls[0] + " 次）"
                        : pseudoToolCall ? "输出疑似伪工具调用或技能重试文本，已拦截" : null;
        recordStage(
                stageKey,
                text.isBlank() ? AgentRunRecord.STATUS_EMPTY : AgentRunRecord.STATUS_SUCCESS,
                toolCalls[0],
                toolError[0] ? 1 : 0,
                validationPassed(stageKey, toolError[0]),
                text.length(),
                elapsedMs,
                stageError,
                callContext);
        if (pseudoToolCall) {
            throw new PayrollException(
                    "智能体「" + stageLabel + "」返回了工具或技能调用说明而不是答复；角色技能已由系统预加载，"
                            + "无需再次加载。请重试，或改用更大的模型（当前 " + turnModelId() + "）");
        }
        return new StageResult(text, List.copyOf(targets), elapsedMs, toolError[0]);
    }

    private void recordStage(
            String stageKey,
            String status,
            int toolCalls,
            int toolErrors,
            Boolean validationPassed,
            int outputChars,
            long durationMs,
            String errorMessage,
            RuntimeContext callContext) {
        TraceScope scope = callContext == null ? null : callContext.get(TraceScope.class);
        String nodeId =
                scope != null && scope.nodeId() != null && !scope.nodeId().isBlank()
                        ? scope.nodeId()
                        : stageKey;
        String agentId =
                scope != null && scope.agentId() != null && !scope.agentId().isBlank()
                        ? scope.agentId()
                        : builtInAgentId(stageKey);
        String role =
                scope != null && scope.role() != null && !scope.role().isBlank()
                        ? scope.role()
                        : roleOf(stageKey);
        stageRuns.add(
                new PayrollChat.StageRun(
                        nodeId,
                        stageKey,
                        agentId,
                        role,
                        status,
                        toolCalls,
                        toolErrors,
                        validationPassed,
                        outputChars,
                        Math.max(0L, durationMs),
                        errorMessage));
    }

    private void recordSkippedStage(String stageKey, int outputChars) {
        stageRuns.add(
                new PayrollChat.StageRun(
                        stageKey,
                        stageKey,
                        builtInAgentId(stageKey),
                        roleOf(stageKey),
                        AgentRunRecord.STATUS_SKIPPED,
                        0,
                        0,
                        null,
                        Math.max(0, outputChars),
                        0L,
                        null));
    }

    private static Boolean validationPassed(String stageKey, boolean toolError) {
        return "validator".equals(stageKey) ? !toolError : null;
    }

    /**
     * 每轮阶段开始前清空历史上下文，避免模型复述上一轮缓存的员工清单或金额。
     *
     * <p>跨轮记忆改由 {@link ConversationContext} 以“摘要 + 最近轮次”注入本轮输入，
     * 既能解析指代，又不会把历史金额带进工具调用。
     */
    private static void clearHistory(
            HarnessAgent agent, RuntimeContext context, String stageKey) {
        try {
            agent.clearContext(context);
            log.debug("[多智能体][{}] 已清理历史上下文", stageKey);
        } catch (RuntimeException e) {
            log.warn("[多智能体][{}] 清理历史上下文失败：{}", stageKey, rootMessage(e));
        }
    }

    /** 达到阈值时把较早轮次交给压缩器折叠成摘要；压缩失败只丢弃最早轮次，不阻断本轮回答。 */
    private void prepareContext(
            ConversationContext conversation, ChatStreamListener listener, HarnessAgent summarizer) {
        if (conversation.isEmpty()) {
            return;
        }
        if (!conversation.needsCompression()) {
            return;
        }
        List<ConversationContext.Turn> batch = conversation.compressionBatch();
        if (batch.isEmpty()) {
            return;
        }
        listener.onPhase("正在压缩会话上下文（" + batch.size() + " 轮）…");
        long startedAt = System.currentTimeMillis();
        try {
            String summary = summarize(conversation, batch, summarizer);
            if (summary.isBlank()) {
                throw new PayrollException("上下文压缩结果为空");
            }
            String rejected = SummaryQuality.rejectionReason(summary);
            if (rejected != null) {
                IdentityMetrics.summaryRejected();
                conversation.discardOldest(
                        batch.size(), "（早期 " + batch.size() + " 轮对话摘要未通过质量门已省略）");
                persistContext(conversation);
                log.warn(
                        "[上下文] 摘要未通过质量门（{}），降级丢弃最早 {} 轮：长度={}，原文={}",
                        rejected,
                        batch.size(),
                        summary.length(),
                        preview(summary, 80));
                return;
            }
            conversation.applySummary(summary, batch.size());
            persistContext(conversation);
            memory.indexSummary(
                    userId,
                    sessionId,
                    conversation.summarizedTurns(),
                    conversation.summary());
            listener.onContextCompressed(
                    batch.size(),
                    conversation.recentTurnCount(),
                    conversation.summarizedTurns());
            log.info(
                    "[上下文] 压缩完成：折叠 {} 轮，保留 {} 轮，摘要 {} 字，耗时={}ms",
                    batch.size(),
                    conversation.recentTurnCount(),
                    conversation.summary().length(),
                    System.currentTimeMillis() - startedAt);
        } catch (RuntimeException e) {
            conversation.discardOldest(
                    batch.size(), "（早期 " + batch.size() + " 轮对话因压缩失败已省略）");
            persistContext(conversation);
            log.warn(
                    "[上下文] 压缩失败，降级为丢弃最早 {} 轮：{}",
                    batch.size(),
                    rootMessage(e));
        }
    }

    private String summarize(
            ConversationContext conversation,
            List<ConversationContext.Turn> batch,
            HarnessAgent summarizer) {
        clearHistory(summarizer, sessionContext, "summarizer");
        String prompt = ConversationContext.summaryPrompt(conversation.summary(), batch);
        log.debug("[上下文] 压缩输入：\n{}", prompt);
        Msg result = summarizer.call(prompt, sessionContext).block(SUMMARY_TIMEOUT);
        return result == null || result.getTextContent() == null
                ? ""
                : result.getTextContent().trim();
    }

    private void persistContext(ConversationContext conversation) {
        if (sessionId <= 0) {
            return;
        }
        try {
            contextStore.saveContext(sessionId, conversation.snapshot());
        } catch (RuntimeException e) {
            log.warn("[上下文] 保存摘要失败：sessionId={}，原因={}", sessionId, rootMessage(e));
        }
    }

    /**
     * 按水位读取最近窗口：水位已落库的会话只读 {@code message_id > 水位} 的最近 {@code window} 条；
     * 存量会话（水位为 0）只做一次全量读取，随后把窗口边界回填为水位。
     */
    private static ConversationContext loadContext(
            ChatContextStore store, long sessionId, int window) {
        if (sessionId <= 0) {
            return new ConversationContext("", 0);
        }
        try {
            ChatContextSnapshot snapshot = store.loadContext(sessionId);
            if (snapshot.throughMessageId() > 0) {
                return ConversationContext.from(
                        snapshot,
                        store.messagesRecent(sessionId, snapshot.throughMessageId(), window));
            }
            return backfillLegacyContext(store, sessionId, snapshot, window);
        } catch (RuntimeException e) {
            log.warn(
                    "[上下文] 加载失败，按空上下文继续：sessionId={}，原因={}",
                    sessionId,
                    rootMessage(e));
            return new ConversationContext("", 0);
        }
    }

    private static ConversationContext backfillLegacyContext(
            ChatContextStore store, long sessionId, ChatContextSnapshot snapshot, int window) {
        ConversationContext legacy =
                ConversationContext.from(snapshot, store.messages(sessionId));
        legacy.backfillLegacyWindow(Math.max(ConversationContext.KEEP_RECENT_TURNS, window / 2));
        if (legacy.throughMessageId() > snapshot.throughMessageId()) {
            try {
                store.saveContext(sessionId, legacy.snapshot());
            } catch (RuntimeException e) {
                log.warn(
                        "[上下文] 回填水位失败：sessionId={}，原因={}", sessionId, rootMessage(e));
            }
        }
        return legacy;
    }

    private static String validationInput(
            String question, String calculation, List<CalcTarget> targets) {
        String objects =
                targets.stream()
                        .map(target -> "- " + target.employeeId() + " | " + target.period())
                        .collect(Collectors.joining("\n"));
        return """
                【用户问题】
                %s

                【计算智能体记录】
                %s

                【核算对象（必须逐个调用 validate_payroll，最多处理前 3 个）】
                %s

                请按你的角色输出验证记录，不要给最终用户答复。
                """
                .formatted(question, calculation, objects);
    }

    static String accountingInput(String question, String calculation, String validation) {
        return """
                【用户问题】
                %s

                【计算智能体记录】
                %s

                【验证智能体记录】
                %s

                请基于以上两份记录生成最终 HR 答复。不得改动任何金额；验证不通过时必须明确提示暂不可发薪。
                """
                .formatted(question, calculation, validation);
    }

    /** 从工具参数里提取需要验证的员工与期间；批量核算会展开为最多 3 名员工做抽检。 */
    private void collectTargets(String toolName, String argsJson, List<CalcTarget> targets) {
        if (toolName == null || argsJson == null || argsJson.isBlank()) {
            return;
        }
        JsonNode args;
        try {
            args = JSON.readTree(argsJson);
        } catch (JsonProcessingException e) {
            log.debug("[多智能体] 无法解析工具参数：{}", preview(argsJson, 200));
            return;
        }
        String period = text(args, "period");
        if (period.isBlank()) {
            return;
        }
        switch (toolName) {
            case "calculate_payroll", "generate_payslip" ->
                    addTarget(targets, text(args, "employee_id"), period);
            case "calculate_department_payroll" ->
                    addDepartmentTargets(targets, text(args, "department"), period);
            default -> {
                if (CALCULATION_TOOLS.contains(toolName)) {
                    log.debug("[多智能体] 未识别的核算工具参数：{}", toolName);
                }
            }
        }
    }

    private void addDepartmentTargets(
            List<CalcTarget> targets, String department, String period) {
        String scope = department == null ? "" : department.trim();
        List<Employee> employees =
                engine.employees().stream()
                        .filter(
                                employee ->
                                        scope.isEmpty()
                                                || scope.equals("全部")
                                                || employee.department().equals(scope))
                        .limit(BATCH_VALIDATION_LIMIT)
                        .toList();
        if (employees.isEmpty()) {
            log.warn("[多智能体] 批量核算未匹配到可抽检员工，部门={}", scope);
            return;
        }
        for (Employee employee : employees) {
            addTarget(targets, employee.employeeId(), period);
        }
    }

    private static void addTarget(List<CalcTarget> targets, String employeeId, String period) {
        if (employeeId == null || employeeId.isBlank() || period == null || period.isBlank()) {
            return;
        }
        CalcTarget target = new CalcTarget(employeeId.trim(), period.trim());
        if (!targets.contains(target)) {
            targets.add(target);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? "" : value.asText("").trim();
    }

    private static String argsOf(Map<String, StringBuilder> argsByCall, String toolCallId) {
        StringBuilder args = argsByCall.get(toolCallId);
        return args == null ? "" : args.toString();
    }

    /**
     * 内置工具优先使用采集到的参数与结果；MCP 等外部工具没有采集记录，退化为事件里的参数。
     */
    private ChatToolTrace traceOf(
            ToolTraceRecorder recorder,
            String stageKey,
            ToolResultEndEvent result,
            String args,
            RuntimeContext callContext) {
        TraceScope scope = callContext == null ? null : callContext.get(TraceScope.class);
        ToolTraceRecorder.Entry entry = recorder.take(result.getToolCallName());
        if (entry != null) {
            return ChatToolTrace.draft(
                            result.getToolCallId(),
                            entry.toolName(),
                            stageKey,
                            entry.argsJson(),
                            entry.resultJson(),
                            entry.truncated(),
                            result.getState().name(),
                            entry.durationMs(),
                            entry.employees(),
                            entry.period(),
                            entry.department(),
                            entry.amounts())
                    .withScope(scope);
        }
        ToolTraceExtractor.Evidence evidence = ToolTraceExtractor.extract(args, null);
        return ChatToolTrace.draft(
                        result.getToolCallId(),
                        result.getToolCallName(),
                        stageKey,
                        args,
                        null,
                        false,
                        result.getState().name(),
                        0,
                        evidence.employees(),
                        evidence.period(),
                        evidence.department(),
                        evidence.amounts())
                .withScope(scope);
    }

    @Override
    public String modelId() {
        return PayrollAgentFactory.modelId();
    }

    /** 助手消息落库后回填本轮消息 id，压缩时水位才能推进到精确边界。 */
    @Override
    public void markAssistantMessage(long messageId) {
        synchronized (lock) {
            context.markLastAnswer(messageId);
        }
    }

    /** 本轮固定模型标识：SSE start、路由、缓存作用域与答复元数据必须一致。 */
    private String turnModelId() {
        String value = activeTurnModelId;
        return value == null || value.isBlank() ? PayrollAgentFactory.modelId() : value;
    }

    /** 轮次结束后比较连接是否被切换；仅告警，本轮结果不改用新连接。 */
    private void logModelDrift(String turnModelId) {
        String current = PayrollAgentFactory.modelId();
        if (!current.equals(turnModelId)) {
            log.warn("[模型] 轮次内连接变更，本轮沿用 turnModelId={}，当前={}", turnModelId, current);
        }
    }

    @Override
    public void reset() {
        synchronized (lock) {
            context = new ConversationContext("", 0);
            collectedTraces.clear();
            stageRuns.clear();
            traceRecorder.clear();
            persistContext(context);
            if (team != null) {
                // 智能体实例是进程级共享的，只能清理本会话上下文，不能关闭。
                team.clearSession(sessionContext);
                team = null;
                log.info("[多智能体] 会话已重置，共享智能体实例保留");
            }
        }
    }

    @Override
    public void close() {
        reset();
    }

    /**
     * 按智能体定义取进程级缓存实例；管理员修改定义后签名变化，下一轮自动切换到新实例。
     *
     * @param flowMode 流程生效时不参与核算智能体配置，避免已取消的智能体干扰流程链路
     */
    private static String routerSuffix(String signature) {
        return signature == null || signature.isBlank() ? "" : "|" + signature;
    }

    private SemanticRouteClassifier.Decision semanticDecision(
            KbRoutingPolicy.Result l0, boolean payroll, String question) {
        if (!KbRoutePlanner.semanticEligible(l0, payroll)) {
            return null;
        }
        return semantic.classify(question);
    }

    /** need_kb=true 时流程必须自身具备知识库节点，否则本轮放弃绑定流程（规格 5.6 步骤 4）。 */
    static boolean flowUsable(boolean needKb, boolean flowKbCapable) {
        return !needKb || flowKbCapable;
    }

    /** 方案 B（B0）：执行者开关打开后不再因 need_kb 改道；关闭时保留旧语义。 */
    static boolean shouldRerouteForKb(boolean executorEnabled, boolean needKb, RouteDecision route) {
        return !executorEnabled && needsKbReroute(needKb, route);
    }

    /**
     * 方案 B（B1）：路由器把 need_kb 当成"交给知识库智能体"而退回默认流水线时，
     * 是否改回管理员配置的执行者。仅只读检索且 B0/B1 同时开启时成立。
     */
    static boolean keepPreferredExecutorForKb(
            boolean executorEnabled,
            boolean contextEnabled,
            boolean needKb,
            boolean payroll,
            boolean flowResolved,
            RouteDecision route,
            String kbKind,
            String kbSource) {
        return executorEnabled
                && contextEnabled
                && needKb
                && !payroll
                && !flowResolved
                && route != null
                && route.routed()
                && RouteDecision.TARGET_PIPELINE.equals(route.target())
                && RouteDecision.KB_READ.equals(kbKind)
                && !RouteDecision.KB_SOURCE_FORCE.equals(kbSource);
    }

    /** 模型选中了没有 kb:read 的单智能体时必须显式改道，不能静默丢弃检索需求。 */
    static boolean needsKbReroute(boolean needKb, RouteDecision route) {
        return needKb
                && route != null
                && route.routed()
                && RouteDecision.TARGET_AGENT.equals(route.target())
                && !PayrollAgentFactory.kbSearchNode(null, route.agent());
    }

    /** 纯模型路由；目录读取或调用失败时折成回退决策，不打断对话。 */
    private RouteDecision route(String question, boolean payroll, AgentRouter.Prior prior) {
        if (!router.enabled()) {
            return null;
        }
        List<AgentDefinition> candidates;
        try {
            candidates =
                    AgentRouter.candidates(
                            agentCatalogSupplier == null
                                    ? List.of()
                                    : agentCatalogSupplier.get());
        } catch (RuntimeException e) {
            log.warn("[智能体路由] 读取智能体目录失败，沿用默认链路：{}", rootMessage(e));
            return RouteDecision.fallback("读取智能体目录失败：" + rootMessage(e));
        }
        boolean teamAvailable;
        try {
            teamAvailable = activeTeam.allowed(userId, sessionId);
        } catch (RuntimeException e) {
            log.warn("[智能体路由] 判断团队可用性失败，按不可用处理：{}", rootMessage(e));
            teamAvailable = false;
        }
        try {
            boolean teamOn = teamAvailable;
            // 活跃智能体作为路由默认首选：避免小模型按单字把请求判给其他专家。
            AgentDefinition activeHint = null;
            try {
                activeHint = activeAgentSupplier == null ? null : activeAgentSupplier.get();
            } catch (RuntimeException e) {
                log.debug("[智能体路由] 读取活跃智能体失败，按无偏好处理：{}", rootMessage(e));
            }
            AgentDefinition priorPreferred = priorPreferred(candidates, prior);
            AgentDefinition preferred = priorPreferred == null ? activeHint : priorPreferred;
            Supplier<RouteDecision> llm =
                    () ->
                            router.decide(
                                    question,
                                    candidates,
                                    teamOn,
                                    sessionId + ":" + userId,
                                    payroll,
                                    preferred,
                                    prior);
            // 规格 7：薪酬轮次先过语义桶；off 档直接调用 LLM，与改造前完全一致。
            if (payroll && routeAdvisor.mode().semanticEnabled()) {
                String personaBinding = activeHint == null ? "" : activeHint.id();
                return routeAdvisor
                        .decide(question, candidates, teamOn, "", personaBinding, llm)
                        .decision();
            }
            return nonPayrollFallback(
                    question, payroll, candidates, preferred, llm.get());
        } catch (RuntimeException e) {
            log.warn("[智能体路由] 决策异常，沿用默认链路：{}", rootMessage(e));
            return nonPayrollFallback(
                    question,
                    payroll,
                    candidates,
                    null,
                    RouteDecision.fallback(rootMessage(e)));
        }
    }

    /**
     * 非薪酬问题的确定性兜底：路由超时、调用失败或低置信度时，不能一律回退薪酬流水线，
     * 否则问候、闲聊与其它专家问题都会由薪酬计算智能体作答。
     */
    static RouteDecision nonPayrollFallback(
            String question,
            boolean payroll,
            List<AgentDefinition> candidates,
            AgentDefinition preferred,
            RouteDecision decision) {
        if (payroll) {
            return decision;
        }
        // 已选到具体智能体或团队时尊重模型；只有"未生效"或"非薪酬却选流水线"才兜底。
        boolean pipelineOnNonPayroll =
                decision != null
                        && decision.routed()
                        && RouteDecision.TARGET_PIPELINE.equals(decision.target());
        if (decision != null && decision.routed() && !pipelineOnNonPayroll) {
            return decision;
        }
        AgentDefinition fallback = AgentRouter.fallbackAgent(question, candidates, preferred);
        if (fallback == null) {
            return decision;
        }
        log.info(
                "[智能体路由] 非薪酬问题改走语义兜底（{}）：{}（{}）",
                decision == null
                        ? "路由返回空"
                        : pipelineOnNonPayroll ? "模型选了薪酬流水线" : decision.failureReason(),
                fallback.name(),
                fallback.id());
        return new RouteDecision(
                RouteDecision.TARGET_AGENT,
                fallback,
                pipelineOnNonPayroll
                        ? "非薪酬问题，按语义兜底到匹配智能体"
                        : "路由未生效，按非薪酬问题语义兜底",
                0D,
                null,
                false,
                RouteDecision.KB_NONE,
                RouteDecision.KB_SOURCE_FALLBACK);
    }

    /** 上一轮执行者仍在线且可路由时作为首选，保证追问不换人。 */
    private static AgentDefinition priorPreferred(
            List<AgentDefinition> candidates, AgentRouter.Prior prior) {
        if (prior == null || !prior.present()) {
            return null;
        }
        return candidates.stream().filter(agent -> agent.id().equals(prior.agentId())).findFirst()
                .orElse(null);
    }

    /** 加载路由目标对应的智能体实例；null 表示内置三段流水线。 */
    private PayrollAgentFactory.Team routedTeam(AgentDefinition agent) {
        PayrollAgentFactory.Team routed = PayrollAgentFactory.sharedTeam(engine, agent);
        if (team != routed) {
            log.info(
                    "[智能体路由] 已加载路由目标：{}，缓存条目={}",
                    agent == null ? "内置三段流水线" : agent.name() + "（" + agent.id() + "）",
                    PayrollAgentFactory.cachedAgentCount());
            team = routed;
        }
        return routed;
    }

    private PayrollAgentFactory.Team team(boolean flowMode) {
        AgentDefinition active = flowMode ? null : resolveActiveAgent();
        long startedAt = System.currentTimeMillis();
        PayrollAgentFactory.Team current = PayrollAgentFactory.sharedTeam(engine, active);
        if (team != current) {
            log.info(
                    "[多智能体] 智能体缓存就绪：{}，模式={}，缓存条目={}，耗时={}ms",
                    describe(active),
                    current.pipeline() ? "三段流水线" : "单智能体",
                    PayrollAgentFactory.cachedAgentCount(),
                    System.currentTimeMillis() - startedAt);
            team = current;
        } else {
            log.debug("[多智能体] 复用已缓存智能体：{}", describe(active));
        }
        return current;
    }

    private AgentDefinition resolveActiveAgent() {
        if (activeAgentSupplier == null) {
            return null;
        }
        try {
            return activeAgentSupplier.get();
        } catch (PayrollException e) {
            // 配置了智能体但不可用时必须失败，不能静默回退到薪酬流水线。
            throw e;
        } catch (RuntimeException e) {
            // 与 resolveActiveFlow 对齐：未知异常视为配置/程序故障，直接报错而非更换回答角色。
            throw new PayrollException(
                    "读取核算智能体配置失败，已阻止回退薪酬流水线：" + rootMessage(e), e);
        }
    }

    /** 仅用于 B1 可选改道：配置不可读时保持默认流水线，不阻断本轮对话。 */
    private AgentDefinition preferredActiveAgent() {
        if (activeAgentSupplier == null) {
            return null;
        }
        try {
            return activeAgentSupplier.get();
        } catch (RuntimeException e) {
            log.debug("[知识库][执行者] 读取活跃智能体失败，保持默认流水线：{}", rootMessage(e));
            return null;
        }
    }

    private static String describe(AgentDefinition agent) {
        return agent == null ? "默认流水线" : agent.name() + "(" + agent.id() + ")";
    }

    private static PayrollException chatFailure(RuntimeException e) {
        if (e instanceof PayrollException payrollException) {
            return payrollException;
        }
        return new PayrollException(
                "对话失败："
                        + rootMessage(e)
                        + "。请确认模型服务可用：默认需要先执行 ollama serve，"
                        + "并已拉取 PAYROLL_MODEL 指定的模型；也可配置 DashScope。",
                e);
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        String message = null;
        while (current != null) {
            if (current.getMessage() != null && !current.getMessage().isBlank()) {
                message = current.getMessage();
            }
            current = current.getCause();
        }
        return message == null ? error.getClass().getSimpleName() : message;
    }

    private static String preview(String text, int limit) {
        if (text == null) {
            return "";
        }
        String flattened = text.replaceAll("\\s+", " ").trim();
        return flattened.length() <= limit ? flattened : flattened.substring(0, limit) + "…";
    }

    /**
     * 图编排的节点状态默认按 Java 序列化克隆，阶段结果必须可序列化；
     * 手写编排下这两个 record 仅作为进程内值对象使用，不受影响。
     */
    public record CalcTarget(String employeeId, String period) implements java.io.Serializable {
    }

    /** 动态流程执行结果：只含运行期数据，由调用方决定是否落库。 */
    public record DynamicFlowResult(
            String reply,
            List<CalcTarget> targets,
            List<PayrollChat.StageRun> stages,
            List<ChatToolTrace> traces,
            List<String> tools,
            Map<String, AgentFlowExecutor.NodeResult> nodeResults,
            String streamedText,
            List<Citation> citations) {

        public DynamicFlowResult {
            targets = targets == null ? List.of() : List.copyOf(targets);
            stages = stages == null ? List.of() : List.copyOf(stages);
            traces = traces == null ? List.of() : List.copyOf(traces);
            tools = tools == null ? List.of() : List.copyOf(tools);
            nodeResults = nodeResults == null ? Map.of() : Map.copyOf(nodeResults);
            streamedText = streamedText == null ? "" : streamedText;
            citations = citations == null ? List.of() : List.copyOf(citations);
        }

        public DynamicFlowResult(
                String reply,
                List<CalcTarget> targets,
                List<PayrollChat.StageRun> stages,
                List<ChatToolTrace> traces,
                List<String> tools,
                Map<String, AgentFlowExecutor.NodeResult> nodeResults,
                String streamedText) {
            this(reply, targets, stages, traces, tools, nodeResults, streamedText, List.of());
        }

        public DynamicFlowResult(
                String reply,
                List<CalcTarget> targets,
                List<PayrollChat.StageRun> stages,
                List<ChatToolTrace> traces,
                List<String> tools,
                Map<String, AgentFlowExecutor.NodeResult> nodeResults) {
            this(reply, targets, stages, traces, tools, nodeResults, "", List.of());
        }
    }

    record StageResult(String text, List<CalcTarget> targets, long elapsedMs, boolean toolError)
            implements java.io.Serializable {
        StageResult(String text, List<CalcTarget> targets, long elapsedMs) {
            this(text, targets, elapsedMs, false);
        }
    }

    private record ResolvedFlow(
            FlowDefinition flow, Map<String, AgentDefinition> agents) {
    }
}
