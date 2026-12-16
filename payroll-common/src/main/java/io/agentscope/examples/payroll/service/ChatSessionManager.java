package io.agentscope.examples.payroll.service;

import io.agentscope.examples.payroll.db.JdbcChatStore;
import io.agentscope.examples.payroll.db.JdbcChatTurnStore;
import io.agentscope.examples.payroll.domain.ActionProposal;
import io.agentscope.examples.payroll.domain.ChatContextSnapshot;
import io.agentscope.examples.payroll.domain.ChatMessage;
import io.agentscope.examples.payroll.domain.ChatRouting;
import io.agentscope.examples.payroll.domain.ChatSearchResponse;
import io.agentscope.examples.payroll.domain.ChatSession;
import io.agentscope.examples.payroll.domain.ChatToolTrace;
import io.agentscope.examples.payroll.domain.ChatTurn;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import io.agentscope.examples.payroll.memory.MemorySeed;
import io.agentscope.examples.payroll.memory.MemorySource;
import io.agentscope.examples.payroll.memory.VectorMemoryService;
import io.agentscope.examples.payroll.team.ActiveTeamCoordinator;
import io.agentscope.examples.payroll.team.ShadowEvaluator;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 多用户、多窗口对话管理：每个会话拥有独立的 PayrollChat 实例与消息记录。
 *
 * <p>会话归属在每次读写前校验；同一会话同时只允许一轮回答，避免上下文交错。会话运行时对象
 * 无法跨实例共享，因此缓存在进程内；跨实例互斥统一由 {@link TurnLeaseService} 的轮次租约承担。
 */
public final class ChatSessionManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ChatSessionManager.class);
    private static final String DEFAULT_TITLE = "新会话";
    private static final int TITLE_LIMIT = 24;
    private static final int DEFAULT_MAX_CHATS = 200;
    private static final int DEFAULT_IDLE_MINUTES = 60;
    private static final int DEFAULT_TURN_DEADLINE_MINUTES = 30;
    private static final int DEFAULT_PROGRESS_TIMEOUT_SECONDS = 300;
    private static final int DEFAULT_EVENT_POLLER_THREADS = 4;
    private static final int DEFAULT_EVICT_INTERVAL_SECONDS = 5;
    private static final int SEARCH_KEYWORD_LIMIT = 64;
    private static final int SEARCH_RESULT_LIMIT = 50;

    private final JdbcChatStore store;
    private final PayrollChatFactory chatFactory;
    private final VectorMemoryService memory;
    private final StaticRunRecorder runs;
    private final ShadowEvaluator shadow;
    private final ActiveTeamCoordinator activeTeams;
    private final AuditService audit;
    private final JdbcChatTurnStore turnStore;
    private final TurnLeaseService leases;
    private final TurnEventBus events;
    private final TurnEventFanout fanout;
    private final String nodeId;
    private final ChatInstanceCache chatCache;
    private final Map<Long, StaticRunRecorder.ActiveRun> activeRuns = new ConcurrentHashMap<>();
    private final Map<Long, String> questions = new ConcurrentHashMap<>();
    private final Set<Long> busy = ConcurrentHashMap.newKeySet();
    private final Set<String> remoteExecuting = ConcurrentHashMap.newKeySet();
    private final Map<String, Heartbeat> executing = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeatScheduler;
    private final ScheduledExecutorService scanScheduler;
    private final ScheduledExecutorService cleanupScheduler;
    private final int turnRetentionDays;
    private final long staleMillis;
    private final Duration turnDeadline;
    private final long progressTimeoutMillis;

    public static Builder builder(JdbcChatStore store, PayrollChatFactory chatFactory) {
        return new Builder(store, chatFactory);
    }

    /** 会话管理依赖较多，用建造者收敛默认值与可选装配，避免长参数构造链。 */
    public static final class Builder {

        private final JdbcChatStore store;
        private final PayrollChatFactory chatFactory;
        private VectorMemoryService memory = VectorMemoryService.disabled();
        private StaticRunRecorder runs = StaticRunRecorder.disabled();
        private ShadowEvaluator shadow = ShadowEvaluator.disabled();
        private ActiveTeamCoordinator activeTeams = ActiveTeamCoordinator.disabled();
        private int maxCachedChats = DEFAULT_MAX_CHATS;
        private int cacheIdleMinutes = DEFAULT_IDLE_MINUTES;
        private int evictIntervalSeconds = DEFAULT_EVICT_INTERVAL_SECONDS;
        private AuditService audit;
        private JdbcChatTurnStore turnStore;
        private TurnLeaseService leases = TurnLeaseService.disabled();
        private TurnEventBus events = new InMemoryTurnEventBus();
        private String nodeId = "local";
        private int heartbeatSeconds = 10;
        private int turnDeadlineMinutes = DEFAULT_TURN_DEADLINE_MINUTES;
        private int progressTimeoutSeconds = DEFAULT_PROGRESS_TIMEOUT_SECONDS;
        private int turnRetentionDays;
        private int turnCleanupIntervalMinutes;
        private int eventPollerThreads = DEFAULT_EVENT_POLLER_THREADS;
        private SseFanoutSettings sseSettings;

        private Builder(JdbcChatStore store, PayrollChatFactory chatFactory) {
            this.store = store;
            this.chatFactory = chatFactory;
        }

        public Builder memory(VectorMemoryService memory) {
            this.memory = memory;
            return this;
        }

        public Builder runs(StaticRunRecorder runs) {
            this.runs = runs;
            return this;
        }

        public Builder shadow(ShadowEvaluator shadow) {
            this.shadow = shadow;
            return this;
        }

        public Builder activeTeams(ActiveTeamCoordinator activeTeams) {
            this.activeTeams = activeTeams;
            return this;
        }

        public Builder maxCachedChats(int maxCachedChats) {
            this.maxCachedChats = maxCachedChats;
            return this;
        }

        public Builder cacheIdleMinutes(int cacheIdleMinutes) {
            this.cacheIdleMinutes = cacheIdleMinutes;
            return this;
        }

        public Builder evictIntervalSeconds(int evictIntervalSeconds) {
            this.evictIntervalSeconds = evictIntervalSeconds;
            return this;
        }

        public Builder audit(AuditService audit) {
            this.audit = audit;
            return this;
        }

        public Builder turnStore(JdbcChatTurnStore turnStore) {
            this.turnStore = turnStore;
            return this;
        }

        public Builder leases(TurnLeaseService leases) {
            this.leases = leases;
            return this;
        }

        public Builder events(TurnEventBus events) {
            this.events = events;
            return this;
        }

        public Builder nodeId(String nodeId) {
            this.nodeId = nodeId;
            return this;
        }

        public Builder heartbeatSeconds(int heartbeatSeconds) {
            this.heartbeatSeconds = heartbeatSeconds;
            return this;
        }

        public Builder turnDeadlineMinutes(int turnDeadlineMinutes) {
            this.turnDeadlineMinutes = turnDeadlineMinutes;
            return this;
        }

        public Builder progressTimeoutSeconds(int progressTimeoutSeconds) {
            this.progressTimeoutSeconds = progressTimeoutSeconds;
            return this;
        }

        public Builder turnRetentionDays(int turnRetentionDays) {
            this.turnRetentionDays = turnRetentionDays;
            return this;
        }

        public Builder turnCleanupIntervalMinutes(int turnCleanupIntervalMinutes) {
            this.turnCleanupIntervalMinutes = turnCleanupIntervalMinutes;
            return this;
        }

        public Builder eventPollerThreads(int eventPollerThreads) {
            this.eventPollerThreads = eventPollerThreads;
            return this;
        }

        public Builder sseSettings(SseFanoutSettings sseSettings) {
            this.sseSettings = sseSettings;
            return this;
        }

        public ChatSessionManager build() {
            return new ChatSessionManager(this);
        }
    }

    private ChatSessionManager(Builder options) {
        this.store = options.store;
        this.chatFactory = options.chatFactory;
        this.memory = options.memory == null ? VectorMemoryService.disabled() : options.memory;
        this.runs = options.runs == null ? StaticRunRecorder.disabled() : options.runs;
        this.shadow = options.shadow == null ? ShadowEvaluator.disabled() : options.shadow;
        this.activeTeams =
                options.activeTeams == null
                        ? ActiveTeamCoordinator.disabled()
                        : options.activeTeams;
        this.audit = options.audit;
        this.turnStore = options.turnStore;
        this.leases = options.leases == null ? TurnLeaseService.disabled() : options.leases;
        this.events = options.events == null ? new InMemoryTurnEventBus() : options.events;
        this.fanout =
                new TurnEventFanout(
                        this.events, 60_000L, options.eventPollerThreads, options.sseSettings);
        this.nodeId =
                options.nodeId == null || options.nodeId.isBlank() ? "node" : options.nodeId;
        int maxCachedChats = Math.max(1, options.maxCachedChats);
        long cacheIdleMillis =
                options.cacheIdleMinutes <= 0
                        ? Long.MAX_VALUE
                        : Duration.ofMinutes(options.cacheIdleMinutes).toMillis();
        long evictIntervalMillis = Math.max(0, options.evictIntervalSeconds) * 1000L;
        this.chatCache =
                new ChatInstanceCache(
                        chatFactory,
                        maxCachedChats,
                        cacheIdleMillis,
                        evictIntervalMillis,
                        busy::contains);
        long heartbeatMillis = Math.max(1L, options.heartbeatSeconds) * 1000L;
        this.staleMillis = Math.max(30_000L, heartbeatMillis * 3L);
        this.turnDeadline = Duration.ofMinutes(Math.max(1, options.turnDeadlineMinutes));
        this.progressTimeoutMillis =
                Math.max(30_000L, Math.max(1, options.progressTimeoutSeconds) * 1000L);
        this.turnRetentionDays = Math.max(0, options.turnRetentionDays);
        this.heartbeatScheduler = scheduler("turn-heartbeat");
        this.scanScheduler = scheduler("turn-stale-scan");
        this.heartbeatScheduler.scheduleWithFixedDelay(
                this::heartbeatExecuting,
                heartbeatMillis,
                heartbeatMillis,
                TimeUnit.MILLISECONDS);
        this.scanScheduler.scheduleWithFixedDelay(
                this::scanStaleTurns, 60_000L, 60_000L, TimeUnit.MILLISECONDS);
        long cleanupMillis = Math.max(0L, options.turnCleanupIntervalMinutes) * 60_000L;
        if (this.turnRetentionDays > 0 && cleanupMillis > 0) {
            this.cleanupScheduler = scheduler("turn-cleanup");
            this.cleanupScheduler.scheduleWithFixedDelay(
                    this::cleanupExpiredTurns,
                    Math.min(cleanupMillis, 5 * 60_000L),
                    cleanupMillis,
                    TimeUnit.MILLISECONDS);
        } else {
            this.cleanupScheduler = null;
        }
    }

    /** 心跳、失联扫描、过期清理互不阻塞：任一任务卡住都不得拖慢其余调度。 */
    private static ScheduledExecutorService scheduler(String name) {
        return Executors.newSingleThreadScheduledExecutor(
                runnable -> {
                    Thread thread = new Thread(runnable, name);
                    thread.setDaemon(true);
                    return thread;
                });
    }

    public List<ChatSession> sessions(long userId) {
        return store.sessions(userId);
    }

    /** 标题/正文检索：关键词必填且限长，结果数量夹取到 1–50。 */
    public ChatSearchResponse search(long userId, String keyword, int limit) {
        String value = keyword == null ? "" : keyword.trim();
        if (value.isEmpty()) {
            throw new PayrollException("请输入搜索关键词");
        }
        if (value.length() > SEARCH_KEYWORD_LIMIT) {
            throw new PayrollException("关键词过长，请控制在 " + SEARCH_KEYWORD_LIMIT + " 字以内");
        }
        int size = Math.max(1, Math.min(SEARCH_RESULT_LIMIT, limit));
        return store.search(userId, value, size);
    }

    public ChatSession create(long userId, String title) {
        return store.create(userId, normalizeTitle(title, DEFAULT_TITLE));
    }

    public ChatSession rename(long userId, long sessionId, String title) {
        store.requireOwned(sessionId, userId);
        String normalized = normalizeTitle(title, null);
        store.rename(sessionId, normalized);
        return store.requireOwned(sessionId, userId);
    }

    public void delete(long userId, long sessionId) {
        store.requireOwned(sessionId, userId);
        if (busy.contains(sessionId)) {
            throw new PayrollException("会话正在生成回答，请稍后再删除");
        }
        chatCache.remove(sessionId);
        store.delete(sessionId);
        memory.onSessionDeleted(userId, sessionId);
    }

    public List<ChatMessage> messages(long userId, long sessionId) {
        store.requireOwned(sessionId, userId);
        return store.messages(sessionId);
    }

    /** 游标翻页：返回 {@code beforeId} 之前（不含）的最近一页，按消息 id 升序。 */
    public List<ChatMessage> messagesBefore(long userId, long sessionId, long beforeId, int limit) {
        store.requireOwned(sessionId, userId);
        return store.messagesBefore(sessionId, beforeId, limit);
    }

    public ChatMessage message(long userId, long sessionId, long messageId) {
        store.requireOwned(sessionId, userId);
        return store.message(sessionId, messageId).orElse(null);
    }

    /** 校验会话归属并返回会话；附件的上传与删除都先走这一步。 */
    public ChatSession session(long userId, long sessionId) {
        return store.requireOwned(sessionId, userId);
    }

    public List<Long> kbSeriesIds(long userId, long sessionId) {
        store.requireOwned(sessionId, userId);
        return store.kbSeriesIds(sessionId);
    }

    public void updateKbSeriesIds(long userId, long sessionId, List<Long> seriesIds) {
        store.requireOwned(sessionId, userId);
        store.saveKbSeriesIds(sessionId, seriesIds);
    }

    public boolean vectorMemoryReady() {
        return memory.ready();
    }

    /** 管理员重建向量索引：清空后按数据库中的历史问题与摘要重灌，返回写入条数。 */
    public int rebuildVectorMemory() {
        List<MemorySeed> seeds = new ArrayList<>();
        for (ChatSession session : store.allSessions()) {
            ChatContextSnapshot snapshot = store.loadContext(session.id());
            if (snapshot.summary() != null && !snapshot.summary().isBlank()) {
                seeds.add(
                        new MemorySeed(
                                session.userId(),
                                session.id(),
                                null,
                                snapshot.summarizedTurns(),
                                MemorySource.SUMMARY,
                                snapshot.summary()));
            }
            int turn = 0;
            for (ChatMessage message : store.messages(session.id())) {
                if (!JdbcChatStore.ROLE_USER.equals(message.role())) {
                    continue;
                }
                turn++;
                seeds.add(
                        new MemorySeed(
                                session.userId(),
                                session.id(),
                                message.id(),
                                turn,
                                MemorySource.QUESTION,
                                message.content()));
            }
        }
        return memory.rebuild(seeds);
    }

    public void reset(long userId, long sessionId) {
        store.requireOwned(sessionId, userId);
        if (busy.contains(sessionId)) {
            throw new PayrollException("会话正在生成回答，请稍后再重置");
        }
        store.clear(sessionId);
        memory.onSessionReset(userId, sessionId);
        if (chatFactory != null) {
            chatFor(userId, sessionId).reset();
        }
        store.touch(sessionId);
    }

    /** 落助手回答及工具追溯，返回消息 id；失败时返回 null，SSE 仍会正常结束。 */
    private Long saveReply(
            long userId, long sessionId, PayrollChat.Reply reply, String turnId) {
        StaticRunRecorder.ActiveRun run = activeRuns.remove(sessionId);
        String question = questions.remove(sessionId);
        try {
            ChatMessage saved =
                    store.appendAssistant(
                            sessionId,
                            reply.reply(),
                            reply.tools(),
                            reply.model(),
                            reply.traces(),
                            reply.routing(),
                            reply.proposals(),
                            turnId,
                            reply.citations());
            log.info(
                    "[会话] 回答已保存：sessionId={}，messageId={}，工具追溯={}条",
                    sessionId,
                    saved.id(),
                    reply.traces() == null ? 0 : reply.traces().size());
            recordProposals(sessionId, saved.id(), reply.proposals());
            PayrollChat.TeamReply team = reply.team();
            if (team != null && team.runId() > 0) {
                if (team.succeeded()) {
                    activeTeams.completeSuccess(
                            team, saved.id(), stagesOf(sessionId), tracesOf(sessionId, saved.id()));
                    cancelRun(run, sessionId, "动态团队已接管本轮回答");
                } else {
                    succeedRun(run, sessionId, saved.id());
                    activeTeams.completeFallback(
                            team, saved.id(), run == null ? 0L : run.runId());
                }
            } else {
                succeedRun(run, sessionId, saved.id());
                shadow.trigger(
                        userId,
                        sessionId,
                        saved.id(),
                        question,
                        run == null ? null : run.runId());
            }
            return saved.id();
        } catch (RuntimeException e) {
            log.error("[会话] 保存回答失败：sessionId={}", sessionId, e);
            failRun(run, sessionId, 0L, "保存回答失败：" + rootMessage(e));
            return null;
        } finally {
            busy.remove(sessionId);
        }
    }

    /** 提案随助手消息落库后写审计；每条提案一条，便于按 proposalId 追溯。 */
    private void recordProposals(long sessionId, long messageId, List<ActionProposal> proposals) {
        if (audit == null || proposals == null || proposals.isEmpty()) {
            return;
        }
        for (ActionProposal proposal : proposals) {
            try {
                audit.record(
                        "chat.action.propose",
                        "chat_action_proposal",
                        proposal.proposalId(),
                        null,
                        Map.of(
                                "session_id", sessionId,
                                "message_id", messageId,
                                "tool_name", proposal.toolName(),
                                "risk_level", proposal.riskLevel(),
                                "safety_source", proposal.safetySource(),
                                "summary", proposal.summary()));
            } catch (RuntimeException e) {
                log.warn(
                        "[审计] 记录提案失败：proposalId={}，原因={}",
                        proposal.proposalId(),
                        rootMessage(e));
            }
        }
    }

    /** 按消息读取计算依据，先校验会话归属。 */
    public List<ChatToolTrace> traces(long userId, long sessionId, long messageId) {
        store.requireOwned(sessionId, userId);
        return store.traces(sessionId, messageId);
    }

    /** 单条助手消息的路由快照；会话不存在或不属于当前用户时按 404 处理。 */
    public ChatRouting routing(long userId, long sessionId, long messageId) {
        ChatSession session =
                store.find(sessionId)
                        .filter(item -> item.userId() == userId)
                        .orElseThrow(() -> new PayrollNotFoundException("会话不存在或无权访问"));
        return store.message(session.id(), messageId)
                .map(ChatMessage::routing)
                .orElseThrow(() -> new PayrollNotFoundException("消息不存在"));
    }

    /** 一轮对话的执行坐标：租约令牌用于续约、写回与故障接管。 */
    public record TurnContext(
            String turnId,
            long userId,
            long sessionId,
            long userMessageId,
            long fencingToken,
            String token,
            String ownerNode,
            PayrollChat chat) {
    }

    /** 一轮对话的开启结果：resumed=true 表示命中幂等键，调用方应续流已有轮次而非再次提交。 */
    public record TurnStart(TurnContext turn, boolean resumed) {
    }

    /** 开启一轮对话：校验归属、抢占租约、落用户消息与轮次行。 */
    public TurnContext beginTurn(long userId, long sessionId, String message) {
        return beginTurn(userId, sessionId, message, nodeId, null).turn();
    }

    public TurnContext beginTurn(long userId, long sessionId, String message, String ownerNode) {
        return beginTurn(userId, sessionId, message, ownerNode, null).turn();
    }

    /** 幂等开启：带客户端请求键时命中既有轮次直接回放，避免网络重试重复建轮次。 */
    public TurnStart beginIdempotentTurn(
            long userId, long sessionId, String message, String clientRequestId) {
        return beginTurn(userId, sessionId, message, nodeId, clientRequestId);
    }

    /**
     * 开启一轮对话。clientRequestId 非空时按（会话 + 请求键）去重：命中则返回既有轮次且
     * 不抢占租约、不写消息、不提交运行期，由调用方按续流或等待终态处理。
     */
    private TurnStart beginTurn(
            long userId,
            long sessionId,
            String message,
            String ownerNode,
            String clientRequestId) {        ChatSession session = store.requireOwned(sessionId, userId);
        String requestId = normalizeRequestId(clientRequestId);
        if (requestId != null && turnStore != null) {
            Optional<ChatTurn> replay = turnStore.findByRequestId(sessionId, requestId);
            if (replay.isPresent()) {
                return new TurnStart(replayContext(replay.get()), true);
            }
        }
        if (!busy.add(sessionId)) {
            // 同键重试时首个请求可能已落库并在执行：返回续流坐标，而不是报「正在生成」。
            if (requestId != null && turnStore != null) {
                Optional<ChatTurn> replay = turnStore.findByRequestId(sessionId, requestId);
                if (replay.isPresent()) {
                    return new TurnStart(replayContext(replay.get()), true);
                }
            }
            throw new PayrollException("该会话正在生成回答，请稍后再试");
        }
        String turnId = TurnLeaseService.newTurnId();
        String resolvedNode = ownerNode == null || ownerNode.isBlank() ? nodeId : ownerNode;
        long fencing = 0L;
        String leaseToken = null;
        ChatTurn created = null;
        try {
            // 围栏令牌与租约放在 try 内：任一失败都要归还 busy，否则该会话会在本进程内锁死。
            fencing = turnStore == null ? System.nanoTime() : turnStore.nextFencing(sessionId);
            Optional<String> lease = leases.acquire(sessionId, turnId, fencing);
            if (lease.isEmpty()) {
                throw new PayrollException("该会话正在其他实例上生成回答，请稍后再试");
            }
            leaseToken = lease.get();
            long userMessageId;
            if (turnStore != null) {
                JdbcChatTurnStore.CreateResult outcome =
                        turnStore.createWithUserMessage(
                                turnId,
                                sessionId,
                                userId,
                                message,
                                resolvedNode,
                                fencing,
                                turnDeadline,
                                requestId);
                if (!outcome.created()) {
                    // 其它节点已用同一键建过轮次：归还本次租约与占用，改由调用方续流。
                    leases.release(sessionId, leaseToken);
                    busy.remove(sessionId);
                    return new TurnStart(replayContext(outcome.turn()), true);
                }
                created = outcome.turn();
                userMessageId = created.userMessageId();
            } else {
                ChatMessage saved =
                        store.append(sessionId, JdbcChatStore.ROLE_USER, message, null, null);
                userMessageId = saved.id();
            }
            questions.put(sessionId, message);
            try {
                memory.indexQuestion(
                        userId, sessionId, userMessageId, store.userTurnCount(sessionId), message);
            } catch (RuntimeException e) {
                log.warn("[记忆] 写入问题向量失败：sessionId={}，原因={}", sessionId, e.getMessage());
            }
            if (DEFAULT_TITLE.equals(session.title())) {
                try {
                    store.rename(sessionId, autoTitle(message));
                } catch (RuntimeException e) {
                    log.warn("[会话] 自动命名失败：sessionId={}，原因={}", sessionId, e.getMessage());
                }
            }
            // Web 节点不执行模型：chatFactory 为空时只负责落轮次，由 agent 节点接管执行。
            PayrollChat chat = chatFactory == null ? null : chatFor(userId, sessionId);
            if (chat != null) {
                leases.track(sessionId, leaseToken);
                executing.put(
                        turnId,
                        new Heartbeat(
                                sessionId,
                                fencing,
                                leaseToken,
                                created == null ? null : created.deadlineAt()));
                startRun(chat, userId, sessionId);
            }
            return new TurnStart(
                    new TurnContext(
                            turnId, userId, sessionId, userMessageId, fencing, leaseToken, ownerNode, chat),
                    false);
        } catch (RuntimeException e) {
            questions.remove(sessionId);
            executing.remove(turnId);
            if (created != null) {
                // 用户消息与轮次已提交：标记失败而不是留下永远 RUNNING 的孤儿。
                try {
                    turnStore.finish(turnId, fencing, ChatTurn.FAILED, 0L, "开启轮次失败");
                } catch (RuntimeException ignored) {
                    log.debug("[轮次] 补偿失败轮次异常：turnId={}", turnId, ignored);
                }
            }
            if (leaseToken != null) {
                leases.release(sessionId, leaseToken);
            }
            busy.remove(sessionId);
            throw e;
        }
    }

    /** 命中幂等键时的续流坐标：不持有租约与本地对话对象，交给续流/等待终态处理。 */
    private static TurnContext replayContext(ChatTurn turn) {
        return new TurnContext(
                turn.turnId(),
                turn.userId(),
                turn.sessionId(),
                turn.userMessageId(),
                turn.fencingToken(),
                null,
                turn.ownerNode(),
                null);
    }

    private static String normalizeRequestId(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > 128) {
            throw new PayrollException("幂等键过长，请控制在 128 字符以内");
        }
        return value;
    }

    /**
     * 运行时节点接管 Web 已开启的轮次：租约令牌不变，不重复写用户消息。
     * 返回空表示轮次已结束、令牌不匹配或已被其它节点持有。
     */
    public Optional<TurnContext> acceptRemoteTurn(
            String turnId,
            long sessionId,
            long userId,
            String message,
            long fencingToken,
            String ownerNode) {
        store.requireOwned(sessionId, userId);
        if (turnStore == null || turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        Optional<ChatTurn> found =
                turnStore
                        .find(turnId)
                        .filter(item -> item.sessionId() == sessionId)
                        .filter(item -> item.fencingToken() == fencingToken)
                        .filter(item -> ChatTurn.RUNNING.equals(item.status()));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        if (!remoteExecuting.add(turnId)) {
            return Optional.empty();
        }
        String token = turnId + ":" + fencingToken;
        if (!leases.takeover(sessionId, token)) {
            remoteExecuting.remove(turnId);
            return Optional.empty();
        }
        try {
            if (!busy.add(sessionId)) {
                leases.release(sessionId, token);
                remoteExecuting.remove(turnId);
                return Optional.empty();
            }
            if (chatFactory == null) {
                leases.release(sessionId, token);
                remoteExecuting.remove(turnId);
                busy.remove(sessionId);
                return Optional.empty();
            }
            PayrollChat chat = chatFor(userId, sessionId);
            if (!turnStore.heartbeat(turnId, fencingToken)) {
                leases.release(sessionId, token);
                remoteExecuting.remove(turnId);
                busy.remove(sessionId);
                return Optional.empty();
            }
            questions.put(sessionId, message);
            executing.put(
                    turnId,
                    new Heartbeat(
                            sessionId, fencingToken, token, found.get().deadlineAt()));
            startRun(chat, userId, sessionId);
            return Optional.of(
                    new TurnContext(
                            turnId,
                            userId,
                            sessionId,
                            found.get().userMessageId(),
                            fencingToken,
                            token,
                            ownerNode == null || ownerNode.isBlank() ? nodeId : ownerNode,
                            chat));
        } catch (RuntimeException e) {
            leases.release(sessionId, token);
            remoteExecuting.remove(turnId);
            busy.remove(sessionId);
            throw e;
        }
    }

    /** 运行时执行结束（成功/失败/取消）后清理本地占用。 */
    public void finishRemoteTurn(String turnId) {
        remoteExecuting.remove(turnId);
        if (turnId != null && !turnId.isBlank()) {
            events.clearCancel(turnId);
        }
    }

    /** 内部取消：不校验用户归属，仅供已签名的 runtime 接口调用。 */
    public boolean cancelInternal(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return false;
        }
        if (turnStore == null) {
            events.cancel(turnId);
            return true;
        }
        Optional<ChatTurn> turn = turnStore.find(turnId);
        if (turn.isEmpty() || ChatTurn.terminal(turn.get().status())) {
            return false;
        }
        events.cancel(turnId);
        return true;
    }

    /** 落助手消息并结束轮次；返回消息 id，保存失败时返回 null。 */
    public Long completeTurn(TurnContext turn, PayrollChat.Reply reply) {
        if (turnCancelled(turn)) {
            discardTurn(turn);
            return null;
        }
        if (turnStore != null) {
            Optional<ChatTurn> current = turnStore.find(turn.turnId());
            if (current.isPresent() && ChatTurn.terminal(current.get().status())) {
                // 重复提交或接管重放：直接复用已落库的终态消息，不再写第二条。
                long existing = current.get().assistantMessageId();
                questions.remove(turn.sessionId());
                finishTurn(turn, current.get().status(), existing, current.get().errorMessage());
                return existing > 0 ? existing : null;
            }
            if (current.isPresent() && current.get().fencingToken() != turn.fencingToken()) {
                releaseTurn(turn, "轮次已被新执行端接管");
                return null;
            }
        }
        Long messageId = saveReply(turn.userId(), turn.sessionId(), reply, turn.turnId());
        if (messageId != null && turn.chat() != null) {
            // 让内存中的会话记录本轮助手消息 id，压缩时才能把水位推进到精确位置。
            turn.chat().markAssistantMessage(messageId);
        }
        finishTurn(
                turn,
                messageId == null ? ChatTurn.FAILED : ChatTurn.SUCCEEDED,
                messageId == null ? 0L : messageId,
                messageId == null ? "保存回答失败" : null);
        return messageId;
    }

    /** 用户已取消：回答不落库，清理运行记录并把轮次标记为 CANCELED。 */
    private void discardTurn(TurnContext turn) {
        questions.remove(turn.sessionId());
        cancelRun(activeRuns.remove(turn.sessionId()), turn.sessionId(), "用户已取消本轮回答");
        finishTurn(turn, ChatTurn.CANCELED, 0L, "用户已取消本轮回答");
    }

    public void failTurn(TurnContext turn, String message) {
        long messageId = 0L;
        questions.remove(turn.sessionId());
        try {
            ChatMessage saved =
                    store.append(
                            turn.sessionId(),
                            JdbcChatStore.ROLE_ERROR,
                            message == null ? "对话失败" : message,
                            null,
                            null);
            messageId = saved.id();
        } catch (RuntimeException e) {
            log.error("[会话] 保存错误消息失败：sessionId={}", turn.sessionId(), e);
        } finally {
            failRun(activeRuns.remove(turn.sessionId()), turn.sessionId(), messageId, message);
            finishTurn(turn, ChatTurn.FAILED, messageId, message);
        }
    }

    /** 请求取消：只写标记，事件消费端据此停止追加输出。 */
    public boolean cancelTurn(long userId, long sessionId, String turnId) {
        store.requireOwned(sessionId, userId);
        if (turnStore == null || turnId == null || turnId.isBlank()) {
            return false;
        }
        Optional<ChatTurn> turn = turnStore.find(turnId);
        if (turn.isEmpty() || turn.get().sessionId() != sessionId) {
            throw new PayrollNotFoundException("轮次不存在");
        }
        if (ChatTurn.terminal(turn.get().status())) {
            return false;
        }
        events.cancel(turnId);
        return true;
    }

    /** 会话当前进行中的轮次；页面刷新后据此找回 turnId。 */
    public ChatTurn runningTurn(long userId, long sessionId) {
        store.requireOwned(sessionId, userId);
        if (turnStore == null) {
            return null;
        }
        return turnStore.findRunning(sessionId).orElse(null);
    }

    /** 轮次执行端是否仍持有租约，用于续流时区分「模型慢」与「节点已失效」。 */
    public boolean leaseAlive(long sessionId) {
        return leases.alive(sessionId);
    }

    /**
     * 判活契约：DB 心跳在 staleMillis 内说明执行端仍存活。
     *
     * <p>Redis 事件缺失或租约查询失败时，不能据此判定轮次死亡；以 runtime 每 10s 写入的
     * {@code chat_turns.heartbeat_at} 为准，只有心跳也过期才允许 expire。
     */
    public boolean heartbeatFresh(ChatTurn turn) {
        LocalDateTime beat = turn == null ? null : turn.heartbeatAt();
        if (beat == null) {
            return false;
        }
        long at = beat.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return System.currentTimeMillis() - at <= staleMillis;
    }

    /** 读取轮次：用于续流前确认归属与状态。 */
    public ChatTurn turn(long userId, long sessionId, String turnId) {
        store.requireOwned(sessionId, userId);
        if (turnStore == null) {
            throw new PayrollNotFoundException("轮次不存在");
        }
        return turnStore
                .find(turnId)
                .filter(item -> item.sessionId() == sessionId)
                .orElseThrow(() -> new PayrollNotFoundException("轮次不存在"));
    }

    /** 写入一条轮次事件并返回序号；增量事件不刷新数据库游标，降低写放大。 */
    public long emit(TurnContext turn, String event, Map<String, Object> data) {
        if (!TurnEventBus.isKnownEvent(event)) {
            // 兼容性检查：新事件仍会下发，但先暴露给发布方登记，避免前后端契约悄悄漂移。
            log.warn("[轮次] 未注册的事件类型：turnId={}，event={}", turn.turnId(), event);
        }
        int[] size = new int[1];
        Map<String, Object> payload =
                TurnEventPayloadLimiter.limit(turn.turnId(), event, data, size);
        long seq = events.append(turn.turnId(), event, payload);
        TurnMetrics.eventBytes(size[0]);
        Heartbeat heartbeat = executing.get(turn.turnId());
        if (heartbeat != null) {
            heartbeat.progress(seq);
        }
        if (turnStore != null && structural(event)) {
            try {
                turnStore.updateLastSeq(turn.turnId(), turn.fencingToken(), seq);
            } catch (RuntimeException e) {
                log.debug("[轮次] 更新事件游标失败：turnId={}，原因={}", turn.turnId(), e.getMessage());
            }
        }
        return seq;
    }

    public List<TurnEventBus.TurnEvent> turnEvents(
            long userId, long sessionId, String turnId, long afterSeq, int max) {
        store.requireOwned(sessionId, userId);
        return events.read(turnId, afterSeq, max);
    }

    /** 该轮次仍可读取的最早事件序号；0 表示没有可用事件。 */
    public long earliestTurnSeq(long userId, long sessionId, String turnId) {
        store.requireOwned(sessionId, userId);
        return events.earliestSeq(turnId);
    }

    /** 冷恢复快照；null 表示没有可用快照，调用方应回退到事件重放。 */
    public TurnEventBus.TurnSnapshot turnSnapshot(
            long userId, long sessionId, String turnId) {
        store.requireOwned(sessionId, userId);
        return events.snapshot(turnId);
    }

    public List<TurnEventBus.TurnEvent> waitTurnEvents(
            long userId, long sessionId, String turnId, long afterSeq, Duration block, int max) {
        store.requireOwned(sessionId, userId);
        // 同一轮次的多个订阅者共享一个节点内读取循环，Redis 读取次数不再随连接数放大。
        return fanout.await(turnId, afterSeq, block, max);
    }

    /** 推送模式订阅：回调在 SSE 写线程执行，调用方不得阻塞或反向调用本类。 */
    public ChatSseSubscription subscribe(
            long userId,
            long sessionId,
            String turnId,
            long afterSeq,
            long deadlineMillis,
            SseCallbacks callbacks) {
        store.requireOwned(sessionId, userId);
        return fanout.subscribe(turnId, Math.max(0L, afterSeq), deadlineMillis, callbacks);
    }

    /**
     * 启动清理与周期扫描共用：先清孤儿轮次，再只终止「心跳超时且租约缺失」的轮次。
     *
     * <p>慢回答只要执行端仍在续租并写心跳就不会被误杀；执行端宕机后租约与心跳同时停止。
     */
    public int expireStaleTurns(Duration olderThan, String reason) {
        if (turnStore == null) {
            return 0;
        }
        int expired = 0;
        try {
            expired += turnStore.expireOrphanedRunning(reason);
        } catch (RuntimeException e) {
            log.warn("[轮次] 清理孤儿轮次失败：{}", e.getMessage());
        }
        try {
            // 绝对截止时间不依赖本机是否持有轮次：执行节点整体失联时由扫描统一收尾。
            expired += turnStore.expireOverdueRunning("轮次超过最长执行时间");
        } catch (RuntimeException e) {
            log.warn("[轮次] 清理超时轮次失败：{}", e.getMessage());
        }
        List<ChatTurn> stale;
        try {
            stale = turnStore.findStaleRunning(olderThan, 200);
        } catch (RuntimeException e) {
            log.warn("[轮次] 查询失联轮次失败：{}", e.getMessage());
            return expired;
        }
        for (ChatTurn turn : stale) {
            boolean alive;
            try {
                alive = leases.alive(turn.sessionId());
            } catch (RuntimeException e) {
                alive = true;
            }
            if (alive) {
                continue;
            }
            try {
                if (turnStore.finish(
                        turn.turnId(), turn.fencingToken(), ChatTurn.EXPIRED, 0L, reason)) {
                    executing.remove(turn.turnId());
                    events.clearCancel(turn.turnId());
                    TurnMetrics.leaseLost();
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("[轮次] 标记失联轮次失败：turnId={}，原因={}", turn.turnId(), e.getMessage());
            }
        }
        if (expired > 0) {
            log.info("[轮次] 标记失联轮次 {} 条：{}", expired, reason);
        }
        return expired;
    }

    private void heartbeatExecuting() {
        if (turnStore == null || executing.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Heartbeat> entry : executing.entrySet()) {
            String turnId = entry.getKey();
            Heartbeat heartbeat = entry.getValue();
            try {
                if (!turnStore.heartbeat(turnId, heartbeat.fencingToken())) {
                    executing.remove(turnId);
                    continue;
                }
            } catch (RuntimeException e) {
                log.debug("[轮次] 心跳写入失败：turnId={}，原因={}", turnId, e.getMessage());
                continue;
            }
            String stalled = heartbeat.stallReason(now, progressTimeoutMillis);
            if (stalled != null) {
                abortStalledTurn(turnId, heartbeat, stalled);
            }
        }
    }

    /** 看门狗主动终止：截止时间已到或 last_seq 长时间不前进。 */
    private void abortStalledTurn(String turnId, Heartbeat heartbeat, String reason) {
        try {
            if (!turnStore.finish(
                    turnId, heartbeat.fencingToken(), ChatTurn.FAILED, 0L, reason)) {
                executing.remove(turnId);
                return;
            }
        } catch (RuntimeException e) {
            log.warn("[轮次] 看门狗结束轮次失败：turnId={}，原因={}", turnId, e.getMessage());
            return;
        }
        executing.remove(turnId);
        remoteExecuting.remove(turnId);
        events.cancel(turnId);
        leases.release(heartbeat.sessionId(), heartbeat.leaseToken());
        busy.remove(heartbeat.sessionId());
        cancelRun(activeRuns.remove(heartbeat.sessionId()), heartbeat.sessionId(), reason);
        log.warn("[轮次] 看门狗终止轮次：turnId={}，原因={}", turnId, reason);
    }

    /** 按保留天数清理历史轮次；DELETE 幂等，重启补跑不会产生额外副作用。 */
    public int cleanupExpiredTurns() {
        if (turnStore == null || turnRetentionDays <= 0) {
            return 0;
        }
        try {
            int deleted = turnStore.cleanup(turnRetentionDays);
            if (deleted > 0) {
                log.info("[轮次] 清理历史轮次 {} 条（保留 {} 天）", deleted, turnRetentionDays);
            }
            return deleted;
        } catch (RuntimeException e) {
            log.warn("[轮次] 清理历史轮次失败：{}", e.getMessage());
            return 0;
        }
    }

    private void scanStaleTurns() {
        try {
            expireStaleTurns(Duration.ofMillis(staleMillis), "心跳超时且租约缺失");
        } catch (RuntimeException e) {
            log.warn("[轮次] 周期扫描失联轮次失败：{}", e.getMessage());
        }
    }

    /** 长时间无事件的运行中轮次标记为过期，避免前端无限等待。 */
    public boolean expireTurn(String turnId, String reason) {
        if (turnStore == null || turnId == null || turnId.isBlank()) {
            return false;
        }
        Optional<ChatTurn> turn = turnStore.find(turnId);
        if (turn.isEmpty() || !ChatTurn.RUNNING.equals(turn.get().status())) {
            return false;
        }
        boolean expired =
                turnStore.finish(
                        turnId, turn.get().fencingToken(), ChatTurn.EXPIRED, 0L, reason);
        if (expired) {
            events.clearCancel(turnId);
        }
        return expired;
    }

    private void finishTurn(
            TurnContext turn, String status, long assistantMessageId, String errorMessage) {
        executing.remove(turn.turnId());
        if (turnStore != null) {
            try {
                turnStore.finish(
                        turn.turnId(),
                        turn.fencingToken(),
                        status,
                        assistantMessageId,
                        errorMessage);
            } catch (RuntimeException e) {
                log.warn("[轮次] 结束轮次失败：turnId={}，原因={}", turn.turnId(), e.getMessage());
            }
        }
        events.clearCancel(turn.turnId());
        leases.release(turn.sessionId(), turn.token());
        busy.remove(turn.sessionId());
    }

    /**
     * 续流结束（轮次终态或客户端断开）后释放本机占用。
     *
     * <p>远程执行时轮次由 runtime 落库，Web 侧不会经过 completeTurn，
     * 必须在续流结束时清掉 busy 与本地锁记录，否则该节点会一直误判会话正在生成。
     */
    public void releaseLocalChat(long sessionId) {
        busy.remove(sessionId);
    }

    /** 未正常结束的轮次兜底释放：标记失败并归还租约与本地占用。 */
    public void releaseTurn(TurnContext turn, String reason) {
        if (turn == null) {
            return;
        }
        finishTurn(turn, ChatTurn.FAILED, 0L, reason);
    }

    private static boolean structural(String event) {
        return !"text".equals(event) && !"thinking".equals(event) && !"tool_args".equals(event);
    }

    public boolean turnCancelled(TurnContext turn) {
        return turn != null && events.cancelled(turn.turnId());
    }

    /** 会话开始后创建静态运行并把坐标注入对话实例；旁路失败不影响对话。 */
    private void startRun(PayrollChat chat, long userId, long sessionId) {
        if (!runs.enabled() || chat == null) {
            return;
        }
        StaticRunRecorder.ActiveRun run = null;
        try {
            run = runs.start(sessionId, userId);
            activeRuns.put(sessionId, run);
            chat.useRunScope(runs.scope(run));
        } catch (RuntimeException e) {
            activeRuns.remove(sessionId);
            if (run != null) {
                try {
                    runs.interrupted(run, 0L, List.of(), List.of());
                } catch (RuntimeException ignored) {
                    log.debug("[动态团队] 清理未启动运行失败", ignored);
                }
            }
            log.warn(
                    "[动态团队] 创建静态运行记录失败：sessionId={}，原因={}",
                    sessionId,
                    e.getMessage());
        }
    }

    private void succeedRun(StaticRunRecorder.ActiveRun run, long sessionId, long messageId) {
        if (run == null) {
            return;
        }
        try {
            runs.succeed(run, messageId, stagesOf(sessionId), tracesOf(sessionId, messageId));
        } catch (RuntimeException e) {
            log.warn("[动态团队] 保存静态运行失败：sessionId={}，原因={}", sessionId, e.getMessage());
        }
    }

    private void cancelRun(StaticRunRecorder.ActiveRun run, long sessionId, String reason) {
        if (run == null) {
            return;
        }
        try {
            runs.cancelled(run, reason);
        } catch (RuntimeException e) {
            log.warn("[动态团队] 取消静态运行失败：sessionId={}，原因={}", sessionId, e.getMessage());
        }
    }

    private List<ChatToolTrace> tracesOf(long sessionId, long messageId) {
        try {
            return store.traces(sessionId, messageId);
        } catch (RuntimeException e) {
            log.warn("[动态团队] 读取本次追溯失败：sessionId={}，原因={}", sessionId, e.getMessage());
            return List.of();
        }
    }

    private void failRun(
            StaticRunRecorder.ActiveRun run, long sessionId, long messageId, String reason) {
        if (run == null) {
            return;
        }
        try {
            runs.fail(run, messageId, stagesOf(sessionId), List.of(), reason);
        } catch (RuntimeException e) {
            log.warn("[动态团队] 保存失败运行失败：sessionId={}，原因={}", sessionId, e.getMessage());
        }
    }

    private List<PayrollChat.StageRun> stagesOf(long sessionId) {
        PayrollChat chat = chatCache.chat(sessionId);
        if (chat == null) {
            return List.of();
        }
        try {
            return chat.stageRuns();
        } catch (RuntimeException e) {
            log.warn("[动态团队] 读取阶段摘要失败：sessionId={}，原因={}", sessionId, e.getMessage());
            return List.of();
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

    public PayrollChat chatFor(long userId, long sessionId) {
        if (chatFactory == null) {
            throw new PayrollException("当前节点未启用智能体运行期，无法执行模型对话");
        }
        return chatCache.getOrCreate(userId, sessionId);
    }

    /** 当前进程缓存的会话数，供监控与测试使用。 */
    public int cachedChatCount() {
        return chatCache.size();
    }

    @Override
    public void close() {
        heartbeatScheduler.shutdownNow();
        scanScheduler.shutdownNow();
        if (cleanupScheduler != null) {
            cleanupScheduler.shutdownNow();
        }
        fanout.close();
        chatCache.closeAll();
        busy.clear();
        executing.clear();
    }

    static final class Heartbeat {

        private final long sessionId;
        private final long fencingToken;
        private final String leaseToken;
        private final long deadlineMillis;
        private volatile long lastSeq = -1L;
        private volatile long lastProgressAt = System.currentTimeMillis();

        Heartbeat(
                long sessionId,
                long fencingToken,
                String leaseToken,
                LocalDateTime deadlineAt) {
            this.sessionId = sessionId;
            this.fencingToken = fencingToken;
            this.leaseToken = leaseToken;
            this.deadlineMillis =
                    deadlineAt == null
                            ? 0L
                            : deadlineAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        }

        private long sessionId() {
            return sessionId;
        }

        private long fencingToken() {
            return fencingToken;
        }

        private String leaseToken() {
            return leaseToken;
        }

        void progress(long seq) {
            lastSeq = seq;
            lastProgressAt = System.currentTimeMillis();
        }

        /** 返回终止原因；null 表示仍在正常推进。 */
        String stallReason(long now, long progressTimeoutMillis) {
            if (deadlineMillis > 0 && now >= deadlineMillis) {
                return "轮次超过最长执行时间";
            }
            if (now - lastProgressAt >= progressTimeoutMillis) {
                return "轮次长时间无事件进展（last_seq=" + lastSeq + "）";
            }
            return null;
        }
    }

    private static String autoTitle(String message) {
        String flattened = message == null ? "" : message.replaceAll("\\s+", " ").trim();
        if (flattened.isEmpty()) {
            return DEFAULT_TITLE;
        }
        return flattened.length() <= TITLE_LIMIT
                ? flattened
                : flattened.substring(0, TITLE_LIMIT) + "…";
    }

    private static String normalizeTitle(String title, String fallback) {
        String value = title == null ? "" : title.replaceAll("\\s+", " ").trim();
        if (value.isEmpty()) {
            if (fallback == null) {
                throw new PayrollException("会话名称不能为空");
            }
            return fallback;
        }
        return value.length() <= 120 ? value : value.substring(0, 120);
    }
}
