package io.agentscope.examples.payroll.config;

import io.agentscope.examples.payroll.db.JdbcAdminRepository;
import io.agentscope.examples.payroll.db.JdbcActionProposalStore;
import io.agentscope.examples.payroll.db.JdbcAgentTeamStore;
import io.agentscope.examples.payroll.db.JdbcApprovalStore;
import io.agentscope.examples.payroll.db.JdbcAuditStore;
import io.agentscope.examples.payroll.db.JdbcChatFeedbackStore;
import io.agentscope.examples.payroll.db.ChatAttachmentStore;
import io.agentscope.examples.payroll.db.ChatDataService;
import io.agentscope.examples.payroll.db.DemoDataSeeder;
import io.agentscope.examples.payroll.db.EmployeeBindingStore;
import io.agentscope.examples.payroll.db.JdbcChatStore;
import io.agentscope.examples.payroll.db.JdbcChatTurnStore;
import io.agentscope.examples.payroll.db.JdbcLlmUsageStore;
import io.agentscope.examples.payroll.db.JobLeaseStore;
import io.agentscope.examples.payroll.jobs.JobLeases;
import io.agentscope.examples.payroll.db.JdbcUserProfileStore;
import io.agentscope.examples.payroll.db.JdbcPayrollRepository;
import io.agentscope.examples.payroll.db.JdbcPayrollRunStore;
import io.agentscope.examples.payroll.db.JdbcAgentDefinitionRepository;
import io.agentscope.examples.payroll.db.JdbcAgentEvalRunStore;
import io.agentscope.examples.payroll.db.ModelCredentialStore;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.ActionProposalMapper;
import io.agentscope.examples.payroll.db.mapper.AdminMapper;
import io.agentscope.examples.payroll.db.mapper.AgentDefinitionMapper;
import io.agentscope.examples.payroll.db.mapper.AgentEvalRunMapper;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper;
import io.agentscope.examples.payroll.db.mapper.AuditMapper;
import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper;
import io.agentscope.examples.payroll.db.mapper.ChatFeedbackMapper;
import io.agentscope.examples.payroll.db.mapper.ChatMapper;
import io.agentscope.examples.payroll.db.mapper.ChatTurnMapper;
import io.agentscope.examples.payroll.db.mapper.DemoDataSeederMapper;
import io.agentscope.examples.payroll.db.mapper.EmployeeBindingMapper;
import io.agentscope.examples.payroll.db.mapper.HealthProbeMapper;
import io.agentscope.examples.payroll.db.mapper.JobLeaseMapper;
import io.agentscope.examples.payroll.db.mapper.LlmUsageMapper;
import io.agentscope.examples.payroll.db.mapper.ModelCredentialMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper;
import io.agentscope.examples.payroll.db.mapper.PromptOverrideMapper;
import io.agentscope.examples.payroll.db.mapper.SkillCreationOriginMapper;
import io.agentscope.examples.payroll.db.mapper.SkillDataStateMapper;
import io.agentscope.examples.payroll.db.mapper.SkillMapper;
import io.agentscope.examples.payroll.db.mapper.UserProfileMapper;
import io.agentscope.examples.payroll.domain.PayrollPolicy;
import io.agentscope.examples.payroll.repository.AgentDefinitionRepository;
import io.agentscope.examples.payroll.health.PayrollReadinessHealthIndicator;
import io.agentscope.examples.payroll.health.RedisHealthProbe;
import io.agentscope.examples.payroll.health.RuntimeHealthService;
import io.agentscope.examples.payroll.memory.AnswerCache;
import io.agentscope.examples.payroll.model.ModelCredentialCipher;
import io.agentscope.examples.payroll.agent.AgentEvalRunStore;
import io.agentscope.examples.payroll.agent.ConfirmationTools;
import io.agentscope.examples.payroll.agent.QuestionTools;
import io.agentscope.examples.payroll.model.ModelOutboundPolicy;
import io.agentscope.examples.payroll.prompt.JdbcPromptOverrideStore;
import io.agentscope.examples.payroll.prompt.PromptOverrideStore;
import io.agentscope.examples.payroll.profile.ProfileMemory;
import io.agentscope.examples.payroll.profile.UserProfileAdminService;
import io.agentscope.examples.payroll.profile.UserProfileMaintenance;
import io.agentscope.examples.payroll.profile.UserProfileStore;
import io.agentscope.examples.payroll.service.ModelCredentialService;
import io.agentscope.examples.payroll.skill.ModelConnectionRegistry;
import io.agentscope.examples.payroll.skill.NacosSkillSettings;
import io.agentscope.examples.payroll.memory.SemanticCacheService;
import io.agentscope.examples.payroll.memory.SemanticCacheSettings;
import io.agentscope.examples.payroll.memory.VectorMemoryService;
import io.agentscope.examples.payroll.memory.VectorMemorySettings;
import io.agentscope.examples.payroll.service.ActionContributor;
import io.agentscope.examples.payroll.service.ActionExecutor;
import io.agentscope.examples.payroll.service.ActionProposalService;
import io.agentscope.examples.payroll.service.AdminWriteLock;
import io.agentscope.examples.payroll.service.AgentStatsService;
import io.agentscope.examples.payroll.service.ApprovalService;
import io.agentscope.examples.payroll.service.AuditService;
import io.agentscope.examples.payroll.service.AuthService;
import io.agentscope.examples.payroll.service.ChatFeedbackService;
import io.agentscope.examples.payroll.service.ChatQuotaService;
import io.agentscope.examples.payroll.service.ChatSessionManager;
import io.agentscope.examples.payroll.service.ConfigChangeBus;
import io.agentscope.examples.payroll.service.DefaultActionExecutor;
import io.agentscope.examples.payroll.service.DryRunEmailGateway;
import io.agentscope.examples.payroll.service.ExcelExporter;
import io.agentscope.examples.payroll.service.ExcelImportService;
import io.agentscope.examples.payroll.service.ExecutorMetrics;
import io.agentscope.examples.payroll.service.InMemoryTurnEventBus;
import io.agentscope.examples.payroll.service.LlmUsageService;
import io.agentscope.examples.payroll.service.LoginRateLimiter;
import io.agentscope.examples.payroll.service.PayrollChatFactory;
import io.agentscope.examples.payroll.service.PayrollEngine;
import io.agentscope.examples.payroll.service.PayrollRunService;
import io.agentscope.examples.payroll.service.RedisConfigChangeBus;
import io.agentscope.examples.payroll.service.RedisTurnEventBus;
import io.agentscope.examples.payroll.service.SandboxClient;
import io.agentscope.examples.payroll.service.SandboxGateway;
import io.agentscope.examples.payroll.service.SseFanoutSettings;
import io.agentscope.examples.payroll.service.StaticRunRecorder;
import io.agentscope.examples.payroll.service.TeamRunQueryService;
import io.agentscope.examples.payroll.service.TokenBudgetService;
import io.agentscope.examples.payroll.service.TurnEventBus;
import io.agentscope.examples.payroll.service.TurnLeaseService;
import io.agentscope.examples.payroll.service.TurnMetrics;
import io.agentscope.examples.payroll.skill.NacosAgentRegistry;
import io.agentscope.examples.payroll.skill.NacosFlowRegistry;
import io.agentscope.examples.payroll.skill.NacosRuntimeSettings;
import io.agentscope.examples.payroll.skill.NacosSkillRegistry;
import io.agentscope.examples.payroll.skill.SkillStore;
import io.agentscope.examples.payroll.skill.SkillCreationOriginStore;
import io.agentscope.examples.payroll.skill.SkillDataStateRefresher;
import io.agentscope.examples.payroll.skill.SkillDataStateStore;
import io.agentscope.examples.payroll.skill.SkillExecutionSettings;
import io.agentscope.examples.payroll.skill.SkillFileSettings;
import io.agentscope.examples.payroll.skill.SkillImportService;
import io.agentscope.examples.payroll.skill.SkillImportSettings;
import io.agentscope.examples.payroll.skill.SkillTemplates;
import io.agentscope.examples.payroll.skill.SkillWriteDao;
import io.agentscope.examples.payroll.skill.JdbcSkillCreationOriginStore;
import io.agentscope.examples.payroll.skill.JdbcSkillDataStateStore;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.examples.payroll.skill.BuiltInSkillRepository;
import io.agentscope.examples.payroll.skill.CompositeSkillRepository;
import io.agentscope.examples.payroll.skill.DbSkillRepository;
import io.agentscope.examples.payroll.skill.JdbcSkillStore;
import io.agentscope.examples.payroll.skill.LocalDiskSkillBlobStore;
import io.agentscope.examples.payroll.skill.SkillBlobStore;
import io.agentscope.examples.payroll.skill.SkillInvalidationPoller;
import io.agentscope.examples.payroll.skill.SkillNacosImporter;
import io.agentscope.examples.payroll.skill.SkillNacosSource;
import io.agentscope.examples.payroll.skill.SkillRepositories;
import io.agentscope.examples.payroll.skill.SkillsSource;
import io.agentscope.examples.payroll.team.ActiveTeamCoordinator;
import io.agentscope.examples.payroll.team.ShadowEvaluator;
import io.agentscope.examples.payroll.team.ShadowReportService;
import io.agentscope.examples.payroll.team.TeamAdminService;
import io.agentscope.examples.payroll.team.TeamMode;
import io.agentscope.examples.payroll.team.TeamSettings;
import io.agentscope.examples.payroll.usage.LlmUsageStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.mybatis.spring.annotation.MapperScan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 后端与智能体运行期共享的基础设施装配。
 *
 * <p>这里不出现任何智能体实现类：对话实例由 {@link PayrollChatFactory} 注入，
 * 影子/ACTIVE 团队由 {@link ShadowEvaluator}、{@link ActiveTeamCoordinator} 注入；
 * Web 节点没有这些 Bean 时自动退化为“只落轮次、不执行模型”。
 */
@Configuration(proxyBeanMethods = false)
@MapperScan("io.agentscope.examples.payroll.db.mapper")
@Import(DataSourceConfiguration.class)
public class PayrollCoreConfiguration {

    private static final Logger log = LoggerFactory.getLogger(PayrollCoreConfiguration.class);

    /**
     * 数据库引导：连接由 {@link DataSourceConfiguration} 的唯一 Hikari 池提供，这里只承担迁移与
     * 演示数据种子（M7 再把 Flyway 交给 Boot）。
     */
    @Bean
    public PayrollDatabase payrollDatabase(
            DataSource dataSource, PayrollDbProperties properties, DemoDataSeeder demoDataSeeder) {
        return PayrollDatabase.fromDataSource(dataSource, properties.getUrl(), demoDataSeeder);
    }

    /** 首次启动演示数据种子：走 Mapper + 事务模板，不新增 {@code @Transactional} 入口。 */
    @Bean
    public DemoDataSeeder demoDataSeeder(
            DemoDataSeederMapper demoDataSeederMapper, PlatformTransactionManager transactionManager) {
        return new DemoDataSeeder(demoDataSeederMapper, transactionManager);
    }

    /**
     * 显式声明事务管理器：隔离级别由各处 {@code @Transactional(isolation = READ_COMMITTED)} 指定，
     * 不在此设默认值——MySQL 默认 REPEATABLE READ，双引擎测试会把差异掩盖掉（规格 §5.0.3）。
     */
    @Bean
    public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    /** 启动/周期任务的数据库租约；多副本只允许持约节点执行。 */
    @Bean
    public JobLeaseStore jobLeaseStore(JobLeaseMapper jobLeaseMapper) {
        return new JobLeaseStore(jobLeaseMapper);
    }

    @Bean
    public JobLeases jobLeases(
            JobLeaseStore jobLeaseStore,
            @Value("${payroll.jobs.lease-enabled:true}") boolean enabled,
            @Value("${payroll.node-id:local}") String nodeId,
            @Value("${payroll.jobs.lease-seconds:120}") int leaseSeconds) {
        return new JobLeases(jobLeaseStore, enabled, nodeId, leaseSeconds);
    }

    /** redis profile 下注入 StringRedisTemplate；未启用 Redis 时为 null，限流/配额自动回退内存。 */
    @Bean
    public LoginRateLimiter loginRateLimiter(
            ObjectProvider<StringRedisTemplate> redisProvider,
            @Value("${payroll.security.login-max-failures:5}") int maxFailures,
            @Value("${payroll.security.login-lock-minutes:5}") int lockMinutes) {
        return new LoginRateLimiter(redisProvider.getIfAvailable(), maxFailures, lockMinutes);
    }

    /** 部署模式：single 保留本地降级，cluster 对 Redis 能力快速失败。 */
    @Bean
    public DeploymentMode deploymentMode(@Value("${payroll.deployment.mode:single}") String mode) {
        DeploymentMode parsed = DeploymentMode.parse(mode);
        TurnMetrics.configureDeploymentMode(parsed.value());
        log.info(
                "[部署] 模式={}：{}",
                parsed.value(),
                parsed.cluster() ? "租约/事件/配额不回退进程内实现" : "Redis 故障时允许本地降级");
        return parsed;
    }

    /** Redis 健康探针：30s 写探针 + 持久化判定；cluster 下参与 readiness 硬判定。 */
    @Bean(destroyMethod = "close")
    public RedisHealthProbe redisHealthProbe(
            ObjectProvider<StringRedisTemplate> redisProvider,
            DeploymentMode deploymentMode,
            MeterRegistry registry) {
        return new RedisHealthProbe(redisProvider.getIfAvailable(), deploymentMode, registry);
    }

    /** readiness 只查 DB + Redis；ES/Nacos 留在各自详情里，不参与摘流。 */
    @Bean(name = "payrollReadiness")
    public PayrollReadinessHealthIndicator payrollReadiness(
            HealthProbeMapper healthProbeMapper,
            RedisHealthProbe redisHealthProbe,
            DeploymentMode deploymentMode,
            @Value("${payroll.health.readiness-deps:db,redis}") String readinessDeps,
            MeterRegistry registry) {
        return new PayrollReadinessHealthIndicator(
                healthProbeMapper, redisHealthProbe, deploymentMode, readinessDeps, registry);
    }

    /** /health 的组件快照：db/redis/skills/es，只回状态，不暴露地址与账号。 */
    @Bean
    public RuntimeHealthService runtimeHealthService(
            HealthProbeMapper healthProbeMapper,
            RedisHealthProbe redisHealthProbe,
            DeploymentMode deploymentMode,
            SkillStore skillStore,
            VectorMemoryService vectorMemoryService,
            @Value("${payroll.health.skills-stale-seconds:300}") long skillsStaleSeconds) {
        return new RuntimeHealthService(
                healthProbeMapper,
                redisHealthProbe,
                deploymentMode,
                skillStore,
                vectorMemoryService,
                skillsStaleSeconds);
    }

    @Bean
    public ChatQuotaService chatQuotaService(
            ObjectProvider<StringRedisTemplate> redisProvider,
            DeploymentMode deploymentMode,
            @Value("${payroll.chat.max-concurrent-per-user:2}") int maxConcurrent,
            @Value("${payroll.chat.quota-ttl-minutes:35}") int quotaTtlMinutes,
            @Value("${payroll.chat.turn-max-minutes:30}") int turnMaxMinutes,
            @Value("${payroll.chat.quota-fail-mode:}") String quotaFailMode,
            @Value("${payroll.node-id:local}") String nodeId) {
        if (quotaTtlMinutes <= turnMaxMinutes) {
            log.warn(
                    "[对话] 配额 TTL {} 分钟不大于轮次上限 {} 分钟，已按轮次上限 +1 分钟生效",
                    quotaTtlMinutes,
                    turnMaxMinutes);
        }
        int ttlMinutes = Math.max(quotaTtlMinutes, turnMaxMinutes + 1);
        boolean failFast;
        if (quotaFailMode == null || quotaFailMode.isBlank()) {
            failFast = deploymentMode.cluster();
        } else if ("deny".equalsIgnoreCase(quotaFailMode.trim())) {
            failFast = true;
        } else if ("local".equalsIgnoreCase(quotaFailMode.trim())) {
            failFast = false;
            if (deploymentMode.cluster()) {
                log.warn(
                        "[对话] cluster 模式忽略 quota-fail-mode=local：Redis 故障时仍拒绝新请求");
                failFast = true;
            }
        } else {
            log.warn("[对话] 未知 quota-fail-mode={}，按部署模式默认处理", quotaFailMode);
            failFast = deploymentMode.cluster();
        }
        return new ChatQuotaService(
                redisProvider.getIfAvailable(),
                maxConcurrent,
                Duration.ofMinutes(ttlMinutes),
                deploymentMode,
                nodeId,
                failFast);
    }

    @Bean
    public JdbcChatTurnStore chatTurnStore(ChatMapper chatMapper, ChatTurnMapper turnMapper) {
        return new JdbcChatTurnStore(chatMapper, turnMapper);
    }

    /** 轮次租约：30 秒 TTL + 10 秒心跳，节点崩溃后可被其它实例接管。 */
    @Bean(destroyMethod = "close")
    public TurnLeaseService turnLeaseService(
            ObjectProvider<StringRedisTemplate> redisProvider,
            DeploymentMode deploymentMode,
            @Value("${payroll.chat.turn-lease-seconds:30}") int ttlSeconds,
            @Value("${payroll.chat.turn-heartbeat-seconds:10}") int heartbeatSeconds) {
        return new TurnLeaseService(
                redisProvider.getIfAvailable(), ttlSeconds, heartbeatSeconds, deploymentMode);
    }

    /**
     * 管理面写锁：Nacos 的读改写不是 CAS，多副本并发保存会静默丢更新。用 Redis 把同一份配置
     * （每个 dataId / 每项技能一条锁）的写路径串行化；cluster 下 Redis 不可用直接 503，
     * single 下回退进程内互斥。revision 校验保留，用于识别前端拿着旧版本提交。
     */
    @Bean
    public AdminWriteLock adminWriteLock(
            ObjectProvider<StringRedisTemplate> redisProvider,
            DeploymentMode deploymentMode,
            @Value("${payroll.admin.write-lock.ttl-seconds:30}") int ttlSeconds,
            @Value("${payroll.admin.write-lock.wait-millis:2000}") long waitMillis) {
        return new AdminWriteLock(
                redisProvider.getIfAvailable(), deploymentMode, ttlSeconds, waitMillis);
    }

    /**
     * 跨节点配置失效：写节点成功持久化后经 Redis pub/sub 通知其它节点立即清快照；
     * 没有 Redis（单机/测试）或显式关闭时退化为空实现，各注册表仍靠 TTL 兜底。
     * 消息至多一次，只清缓存不主动重载，避免读到 Nacos 客户端尚未刷新的旧内容。
     */
    @Bean(destroyMethod = "close")
    public ConfigChangeBus configChangeBus(
            ObjectProvider<StringRedisTemplate> redisProvider,
            MeterRegistry meterRegistry,
            @Value("${payroll.config.invalidation.enabled:true}") boolean enabled) {
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (!enabled) {
            log.info("[配置失效] 已关闭跨节点失效，各注册表仅靠 TTL 兜底");
            return ConfigChangeBus.noop();
        }
        if (redis == null) {
            log.info("[配置失效] 未启用 Redis，跨节点失效退化为各注册表 TTL 兜底");
            return ConfigChangeBus.noop();
        }
        return new RedisConfigChangeBus(redis, meterRegistry);
    }

    /** 轮次事件：有 Redis 时跨节点续流，否则退化为进程内事件。 */
    @Bean
    public TurnEventBus turnEventBus(
            ObjectProvider<StringRedisTemplate> redisProvider,
            DeploymentMode deploymentMode,
            @Value("${payroll.chat.turn-event-ttl-hours:24}") int ttlHours,
            @Value("${payroll.chat.turn-event-max:10000}") int maxEvents,
            @Value("${payroll.chat.turn-max-minutes:30}") int turnMaxMinutes) {
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            if (deploymentMode.cluster()) {
                throw new IllegalStateException(
                        "cluster 模式必须配置 Redis：轮次事件总线不再回退进程内实现");
            }
            return new InMemoryTurnEventBus();
        }
        return new RedisTurnEventBus(
                redis, ttlHours, maxEvents, turnMaxMinutes, deploymentMode);
    }

    /**
     * 语义缓存：默认关闭；连接参数复用向量记忆的 ES / 嵌入服务，索引与阈值独立。
     * 有 Redis 时精确缓存跨节点共享，否则退化为进程内缓存。
     */
    @Bean(destroyMethod = "close")
    public AnswerCache answerCache(
            @Value("${payroll.semantic-cache.enabled:false}") boolean enabled,
            @Value("${payroll.memory.es-url:http://localhost:9200}") String esUrl,
            @Value("${payroll.memory.es-username:}") String esUsername,
            @Value("${payroll.memory.es-password:}") String esPassword,
            @Value("${payroll.memory.embedding-base-url:http://localhost:11434}")
                    String embeddingBaseUrl,
            @Value("${payroll.memory.embedding-model:nomic-embed-text}") String embeddingModel,
            @Value("${payroll.memory.embedding-dim:768}") int embeddingDim,
            @Value("${payroll.memory.embed-timeout:3s}") Duration embedTimeout,
            @Value("${payroll.semantic-cache.index:payroll-semantic-cache-v1}") String index,
            @Value("${payroll.semantic-cache.threshold:0.95}") double threshold,
            @Value("${payroll.semantic-cache.ttl-minutes:30}") int ttlMinutes,
            @Value("${payroll.semantic-cache.max-entries:10000}") int maxEntries,
            ObjectProvider<StringRedisTemplate> redisProvider) {
        return SemanticCacheService.start(
                new SemanticCacheSettings(
                        enabled,
                        esUrl,
                        esUsername,
                        esPassword,
                        index,
                        embeddingBaseUrl,
                        embeddingModel,
                        embeddingDim,
                        embedTimeout,
                        threshold,
                        ttlMinutes,
                        maxEntries),
                redisProvider.getIfAvailable());
    }

    /** 启动时清理过期的语义缓存文档，避免索引无限增长。 */
    @Bean
    public ApplicationRunner semanticCacheCleanupRunner(AnswerCache answerCache) {
        return args -> {
            if (answerCache instanceof SemanticCacheService service) {
                try {
                    service.cleanupExpired();
                } catch (RuntimeException e) {
                    log.warn("[语义缓存] 启动清理失败：{}", e.getMessage());
                }
            }
        };
    }

    @Bean
    public JdbcPayrollRepository payrollRepository(PayrollRepositoryMapper mapper) {
        return new JdbcPayrollRepository(mapper);
    }

    @Bean
    public PayrollEngine payrollEngine(JdbcPayrollRepository repository) {
        PayrollPolicy defaultPolicy = repository.policyFor("默认");
        if (defaultPolicy == null) {
            throw new IllegalStateException("默认城市政策缺失，无法启动");
        }
        return new PayrollEngine(repository, repository, defaultPolicy);
    }

    @Bean
    public JdbcPayrollRunStore payrollRunStore(PayrollRunMapper mapper) {
        return new JdbcPayrollRunStore(mapper);
    }

    @Bean
    public PayrollRunService payrollRunService(
            PayrollEngine engine,
            JdbcPayrollRepository repository,
            JdbcPayrollRunStore runStore,
            @Value("${payroll.output-dir}") String outputDir) {
        return new PayrollRunService(
                engine,
                repository,
                runStore,
                new ExcelExporter(),
                new DryRunEmailGateway(),
                Path.of(outputDir));
    }

    @Bean
    public JdbcApprovalStore approvalStore(ApprovalMapper mapper) {
        return new JdbcApprovalStore(mapper);
    }

    @Bean
    public ApprovalService approvalService(JdbcApprovalStore store, JdbcPayrollRunStore runStore) {
        return new ApprovalService(store, runStore);
    }

    /** 运行时设置单键文档：核算模式、默认流程、核算智能体与写操作确认共用一份。 */
    @Bean
    public NacosRuntimeSettings runtimeSettings(
            AdminWriteLock adminWriteLock, ConfigChangeBus configChangeBus) {
        return new NacosRuntimeSettings(
                NacosSkillSettings.fromEnvironment(), adminWriteLock, configChangeBus);
    }

    /** M5.1：定义来源数据库时的持久化端口；Nacos 模式也注册，便于回滚演练。 */
    @Bean
    public AgentDefinitionRepository agentDefinitionRepository(AgentDefinitionMapper mapper) {
        return new JdbcAgentDefinitionRepository(mapper);
    }

    /**
     * 智能体定义与全局核算智能体设置共享同一实例；定义来源由
     * {@code payroll.definitions.source} 决定（默认 nacos，db 为 M5.1 落库形态）。
     */
    @Bean
    public NacosAgentRegistry agentRegistry(
            NacosRuntimeSettings runtimeSettings,
            AgentDefinitionRepository agentDefinitionRepository,
            AdminWriteLock adminWriteLock,
            ConfigChangeBus configChangeBus,
            @Value("${payroll.definitions.source:nacos}") String definitionsSource) {
        return new NacosAgentRegistry(
                NacosSkillSettings.fromEnvironment(),
                runtimeSettings,
                agentDefinitionRepository,
                definitionsSource,
                adminWriteLock,
                configChangeBus);
    }

    /** M5.1 一次性导入：空表且显式开启时，把 Nacos 现有目录迁入数据库（幂等，多副本由租约互斥）。 */
    @Bean
    @ConditionalOnProperty(
            prefix = "payroll.definitions",
            name = "import-from-nacos",
            havingValue = "true")
    public ApplicationRunner agentDefinitionImportRunner(
            NacosAgentRegistry agentRegistry, JobLeases jobLeases) {
        return args ->
                jobLeases.runIfAcquired(
                        "import.agents", lease -> agentRegistry.importFromNacosIfEmpty());
    }

    /** 流程定义与全局默认流程同样存储于 Nacos，管理台与对话运行时共享同一实例。 */
    @Bean
    public NacosFlowRegistry flowRegistry(
            NacosRuntimeSettings runtimeSettings,
            AdminWriteLock adminWriteLock,
            ConfigChangeBus configChangeBus) {
        return new NacosFlowRegistry(
                NacosSkillSettings.fromEnvironment(),
                runtimeSettings,
                adminWriteLock,
                configChangeBus);
    }

    /**
     * 技能来源开关（规格 §11.1）：单源，切换要重启。不做 {@code both}/热切换——两条写路径互不可见，
     * 热切会让一半请求写进没人读的那一侧。取值非法直接让容器起不来，好过静默按 Nacos 跑。
     */
    @Bean
    public SkillsSource skillsSource(@Value("${payroll.skills.source:nacos}") String source) {
        SkillsSource parsed = SkillsSource.parse(source);
        log.info("[Skill] 技能来源：{}", parsed.value());
        return parsed;
    }

    /** 技能文件字节的按内容寻址存储（规格 §6）。 */
    @Bean
    public SkillBlobStore skillBlobStore(
            @Value("${payroll.skill.blob.root:./data/skill-blobs}") String root,
            @Value("${payroll.skill.blob.max-bytes:524288}") long maxBlobBytes) {
        return new LocalDiskSkillBlobStore(root, maxBlobBytes);
    }

    /** 技能写路径的事务组件：公开入口落盘 blob 后在这里登记版本、清单与指针。 */
    @Bean
    public SkillWriteDao skillWriteDao(SkillMapper mapper) {
        return new SkillWriteDao(mapper);
    }

    /**
     * 技能表仓储。Nacos 源也注册：§11.3 的切换前对账与 §11.4 的回滚演练都要在还没切库时读一次库，
     * 而构造本身不开连接——只有目录创建那一次落盘。
     */
    @Bean
    public JdbcSkillStore jdbcSkillStore(
            PayrollDatabase database,
            SkillMapper mapper,
            SkillWriteDao writeDao,
            SkillBlobStore skillBlobStore) {
        return new JdbcSkillStore(
                database, mapper, writeDao, skillBlobStore, SkillFileSettings.fromEnvironment());
    }

    /** 提示词覆盖（G2）：管理台写入与 runtime 快照刷新共用同一端口；默认开关关闭时只建实例不读行。 */
    @Bean
    public PromptOverrideStore promptOverrideStore(PromptOverrideMapper mapper) {
        return new JdbcPromptOverrideStore(mapper);
    }

    /** 效果评测记录（G5）：eval 用例写入、管理台只读；不参与在线保存路径。 */
    @Bean
    public AgentEvalRunStore agentEvalRunStore(AgentEvalRunMapper mapper) {
        return new JdbcAgentEvalRunStore(mapper);
    }

    /** Nacos 侧技能注册表：现网默认源的管理面读写实现，也是 {@code @Primary SkillStore} 的取值之一。 */
    @Bean
    public NacosSkillRegistry nacosSkillRegistry(
            @Value("${payroll.skill.file-cache.max-entries:128}") int fileCacheMaxEntries,
            @Value("${payroll.skill.file-cache.max-bytes:33554432}") long fileCacheMaxBytes,
            AdminWriteLock adminWriteLock) {
        return new NacosSkillRegistry(fileCacheMaxEntries, fileCacheMaxBytes, adminWriteLock);
    }

    /**
     * 管理面技能存储端口：按 {@code payroll.skills.source} 二选一（规格 §8）。注入方（管理台、
     * Git/ZIP 导入服务、{@code /health}）只认这个端口，换存储不动调用点。
     *
     * <p>{@code @Primary} 是必需的：此刻容器里有三个 {@link SkillStore}（本 bean 与上面两个具体实现），
     * 按接口注入必须有明确胜出者。返回的就是那两个 bean 之一，不是第三个实例。
     */
    @Bean
    @Primary
    public SkillStore skillStore(
            SkillsSource skillsSource,
            NacosSkillRegistry nacosSkillRegistry,
            JdbcSkillStore jdbcSkillStore) {
        SkillStore store = skillsSource == SkillsSource.DB ? jdbcSkillStore : nacosSkillRegistry;
        log.info("[Skill] 管理台读写技能存储：{}", store.location());
        return store;
    }

    /**
     * db 源的运行期读路径（目录快照 + 按内容身份缓存的正文），与 {@link #skillStore} 共用同一个
     * {@link JdbcSkillStore}，管理台写入后缓存联动才是同一份状态。
     */
    @Bean
    @ConditionalOnProperty(prefix = "payroll.skills", name = "source", havingValue = "db")
    public DbSkillRepository dbSkillRepository(
            JdbcSkillStore jdbcSkillStore,
            @Value("${payroll.skill.catalog.ttl-ms:60000}") long catalogTtlMillis) {
        return new DbSkillRepository(jdbcSkillStore, catalogTtlMillis);
    }

    /**
     * 智能体装配用的技能仓库（规格 §11.1）。db 源由容器建好再放进 {@link SkillRepositories#install}
     * 的共享槽位，让读路径复用 Spring 的 {@code PayrollDatabase} 连接池；Nacos 源不注册本 bean，
     * 沿用 {@code shared()} 的懒加载，行为零变化。
     *
     * <p>{@code @Primary} 是必需的：{@link DbSkillRepository} 自身也是 {@code AgentSkillRepository}，
     * db 源下按类型注入会同时命中两个候选，容器直接启动失败（真机第一次拉起 db 源就撞在这）。按类型要
     * 的都是「应用面仓库」，即带内置回退的组合仓库，而不是只看技能表的裸 db 仓库。
     */
    @Bean(destroyMethod = "close")
    @Primary
    @ConditionalOnProperty(prefix = "payroll.skills", name = "source", havingValue = "db")
    public AgentSkillRepository skillRepository(
            JdbcSkillStore jdbcSkillStore, DbSkillRepository dbSkillRepository) {
        AgentSkillRepository repository =
                new CompositeSkillRepository(
                        List.of(dbSkillRepository, new BuiltInSkillRepository()));
        SkillRepositories.install(repository);
        log.info("[Skill] 角色提示词读取技能表 {}，缺失时回退代码内置版本", jdbcSkillStore.location());
        return repository;
    }

    /**
     * 跨实例目录失效轮询（规格 §10）：P0-7 只交付了类，本批接成 bean，启停交给容器。
     * {@code poll-ms <= 0} 时不建线程，只保留同进程写后的主动失效。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "payroll.skills", name = "source", havingValue = "db")
    public SkillInvalidationPoller skillInvalidationPoller(
            JdbcSkillStore jdbcSkillStore,
            DbSkillRepository dbSkillRepository,
            @Value("${payroll.skill.invalidation.poll-ms:15000}") long pollMillis) {
        return new SkillInvalidationPoller(jdbcSkillStore, dbSkillRepository::refresh, pollMillis);
    }

    /** §11.2 的一次性导入器：读端自己开一个 Nacos 客户端，不复用注册表的 TTL 快照（理由见该类注释）。 */
    @Bean
    public SkillNacosImporter skillNacosImporter(JdbcSkillStore jdbcSkillStore) {
        return new SkillNacosImporter(new SkillNacosSource(), jdbcSkillStore);
    }

    /**
     * 技能一次性导入：空表且显式开启时，启动把 Nacos 现有技能灌进技能表（幂等，规格 §11.1）。
     * 与智能体定义的导入开关同构，且同样只在 db 源生效——Nacos 模式下灌库等于制造两个权威。
     */
    @Bean
    @ConditionalOnProperty(prefix = "payroll.skills", name = "import-from-nacos", havingValue = "true")
    public ApplicationRunner skillNacosImportRunner(
            SkillNacosImporter importer, SkillsSource skillsSource, JobLeases jobLeases) {
        return args -> {
            if (skillsSource != SkillsSource.DB) {
                log.info(
                        "[Skill] 来源是 {}，忽略 payroll.skills.import-from-nacos（导入只对 db 源生效）",
                        skillsSource.value());
                return;
            }
            jobLeases.runIfAcquired("import.skills", lease -> importer.importAllIfEmpty());
        };
    }

    /** 技能项目导入：Git 浅克隆或 ZIP 解压后解析并整体发布到当前生效的技能存储源。 */
    @Bean
    public SkillImportService skillImportService(SkillStore skillStore) {
        return new SkillImportService(
                skillStore,
                SkillFileSettings.fromEnvironment(),
                SkillImportSettings.fromEnvironment());
    }

    /** 技能数据工作区的最近观测状态：列表页要按状态过滤，正文与文件页也要显示它。 */
    @Bean
    public SkillDataStateStore skillDataStateStore(SkillDataStateMapper mapper) {
        return new JdbcSkillDataStateStore(mapper);
    }

    /** 技能创建来源（模板/空白/导入）：只在「从模板新建」写，概览页读取。 */
    @Bean
    public SkillCreationOriginStore skillCreationOriginStore(SkillCreationOriginMapper mapper) {
        return new JdbcSkillCreationOriginStore(mapper);
    }

    /** 新建技能的内置模板：从 classpath 读取，不落库、不可编辑。 */
    @Bean
    public SkillTemplates skillTemplates() {
        return new SkillTemplates();
    }

    /** 技能脚本执行配置：环境变量经 application-common.yml 映射，也可由本地配置文件覆盖。 */
    @Bean
    public SkillExecutionSettings skillExecutionSettings(
            @Value("${payroll.sandbox.enabled:false}") String enabled,
            @Value("${payroll.sandbox.url:}") String url,
            @Value("${payroll.sandbox.token:}") String token,
            @Value("${payroll.sandbox.timeout-ms:10000}") int timeoutMs) {
        return SkillExecutionSettings.fromValues(enabled, url, token, timeoutMs);
    }

    /** 沙箱网关：管理台数据页与刷新器共用同一个实例，未配置时是禁用态。 */
    @Bean
    public SandboxGateway skillSandboxGateway(SkillExecutionSettings settings) {
        return new SandboxClient(settings);
    }

    /**
     * 数据状态后台刷新：初始化往往在页面关闭后才完成，只靠「打开时回写」会让列表停在初始化中。
     * 沙箱未启用时 {@link SkillDataStateRefresher#start()} 直接返回，不起线程。
     */
    @Bean(initMethod = "start", destroyMethod = "close")
    public SkillDataStateRefresher skillDataStateRefresher(
            SkillDataStateStore skillDataStateStore, SandboxGateway skillSandboxGateway) {
        return new SkillDataStateRefresher(skillDataStateStore, skillSandboxGateway);
    }

    @Bean(destroyMethod = "close")
    public VectorMemoryService vectorMemoryService(
            @Value("${payroll.memory.enabled:false}") boolean enabled,
            @Value("${payroll.memory.es-url:http://localhost:9200}") String esUrl,
            @Value("${payroll.memory.es-username:}") String esUsername,
            @Value("${payroll.memory.es-password:}") String esPassword,
            @Value("${payroll.memory.index:payroll-chat-memory}") String index,
            @Value("${payroll.memory.embedding-base-url:http://localhost:11434}")
                    String embeddingBaseUrl,
            @Value("${payroll.memory.embedding-model:nomic-embed-text}") String embeddingModel,
            @Value("${payroll.memory.embedding-dim:768}") int embeddingDim,
            @Value("${payroll.memory.embed-timeout:3s}") Duration embedTimeout,
            @Value("${payroll.memory.top-k:5}") int topK,
            @Value("${payroll.memory.min-score:0.55}") double minScore,
            @Value("${payroll.memory.max-inject-chars:1200}") int maxInjectChars,
            @Value("${payroll.memory.async-index:true}") boolean asyncIndex,
            @Value("${payroll.memory.cross-session:false}") boolean crossSession,
            @Value("${payroll.memory.recall-budget-ms:600}") int recallBudgetMs,
            @Value("${payroll.memory.embed-breaker.failures:3}") int breakerFailures,
            @Value("${payroll.memory.embed-breaker.window-seconds:60}") long breakerWindowSeconds,
            @Value("${payroll.memory.embed-breaker.open-seconds:60}") long breakerOpenSeconds,
            @Qualifier("memoryRecallExecutor") Executor recallExecutor) {
        return VectorMemoryService.start(
                new VectorMemorySettings(
                        enabled,
                        esUrl,
                        esUsername,
                        esPassword,
                        index,
                        embeddingBaseUrl,
                        embeddingModel,
                        embeddingDim,
                        embedTimeout,
                        topK,
                        minScore,
                        maxInjectChars,
                        asyncIndex,
                        crossSession,
                        recallBudgetMs,
                        breakerFailures,
                        breakerWindowSeconds,
                        breakerOpenSeconds),
                recallExecutor);
    }

    /**
     * 召回线程池：与索引线程池隔离，避免慢嵌入拖住写入；队列满直接拒绝，本轮不注入历史。
     */
    @Bean(name = "memoryRecallExecutor", destroyMethod = "shutdown")
    public ExecutorService memoryRecallExecutor(
            @Value("${payroll.memory.recall-threads:2}") int threads,
            @Value("${payroll.memory.recall-queue-capacity:16}") int queueCapacity) {
        int poolSize = Math.max(1, threads);
        int capacity = Math.max(1, queueCapacity);
        return new ThreadPoolExecutor(
                poolSize,
                poolSize,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                payrollThreadFactory("payroll-memory-recall"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 多库并行检索线程池：每个库一次召回，队列满直接拒绝，由调用方降级为空结果。
     *
     * <p>与入库（{@code kbIngestExecutor}）、历史记忆召回（{@code memoryRecallExecutor}）
     * 职责不同，不能复用：入库是长任务，召回是短超时任务，混池会互相拖死。
     */
    @Bean(name = "kbSearchExecutor", destroyMethod = "shutdown")
    public ExecutorService kbSearchExecutor(
            @Value("${payroll.kb.search.threads:8}") int threads,
            @Value("${payroll.kb.search.queue-capacity:64}") int queueCapacity) {
        int poolSize = Math.max(1, threads);
        int capacity = Math.max(1, queueCapacity);
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(
                        poolSize,
                        poolSize,
                        0L,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(capacity),
                        payrollThreadFactory("payroll-kb-search"),
                        new ThreadPoolExecutor.AbortPolicy());
        ExecutorMetrics.bind("kbSearch", executor);
        return executor;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** 管理员引导在 Bean 创建期就要查库，必须排在 {@code payrollDatabase} 的 Flyway 迁移之后。 */
    @Bean
    @DependsOn("payrollDatabase")
    public JdbcAdminRepository adminRepository(
            AdminMapper mapper,
            PasswordEncoder passwordEncoder,
            @Value("${payroll.auth.admin-password:admin123}") String adminPassword) {
        JdbcAdminRepository repository = new JdbcAdminRepository(mapper);
        if (repository.ensureAdminUser(passwordEncoder.encode(adminPassword))) {
            if ("admin123".equals(adminPassword)) {
                log.warn("已创建默认管理员 admin / admin123，请登录后立即修改密码");
            } else {
                log.info("已创建管理员 admin，密码取自 PAYROLL_ADMIN_PASSWORD");
            }
        }
        return repository;
    }

    @Bean
    public ChatDataService chatDataService(
            ChatMapper chatMapper,
            ChatTurnMapper turnMapper,
            ActionProposalMapper actionProposalMapper,
            ChatAttachmentMapper chatAttachmentMapper,
            AgentTeamMapper agentTeamMapper,
            ChatFeedbackMapper chatFeedbackMapper) {
        return new ChatDataService(
                chatMapper,
                turnMapper,
                actionProposalMapper,
                chatAttachmentMapper,
                agentTeamMapper,
                chatFeedbackMapper);
    }

    @Bean
    public JdbcChatStore chatStore(
            ChatMapper chatMapper,
            JdbcActionProposalStore actionProposalStore,
            ChatAttachmentStore chatAttachmentStore,
            ChatDataService chatDataService) {
        return new JdbcChatStore(
                chatMapper, actionProposalStore, chatAttachmentStore, chatDataService);
    }

    @Bean
    public EmployeeBindingStore employeeBindingStore(EmployeeBindingMapper mapper) {
        return new EmployeeBindingStore(mapper);
    }

    @Bean
    public ChatAttachmentStore chatAttachmentStore(ChatAttachmentMapper mapper) {
        return new ChatAttachmentStore(mapper);
    }

    @Bean
    public UserProfileStore userProfileStore(UserProfileMapper mapper) {
        return new JdbcUserProfileStore(mapper);
    }

    /** 注入读路径的静态装配；开关关闭时读取一律返回空块，自助接口另行按开关拒绝。 */
    @Bean
    public ApplicationRunner profileMemoryConfigurer(
            UserProfileStore userProfileStore,
            @Value("${payroll.memory.profile.enabled:false}") boolean enabled,
            @Value("${payroll.memory.profile.inject-max-items:10}") int maxItems,
            @Value("${payroll.memory.profile.inject-max-chars:600}") int maxChars) {
        return args -> {
            ProfileMemory.configure(userProfileStore, enabled, maxItems, maxChars);
            log.info(
                    "[工作偏好] 注入读路径：{}，上限 {} 条 / {} 字",
                    enabled ? "已启用" : "已关闭（payroll.memory.profile.enabled=false）",
                    maxItems,
                    maxChars);
        };
    }

    /** 抽取凭证随 chat_turns 同周期清理；只有 web/all 节点执行，runtime 不重复扫库，多副本由租约互斥。 */
    @Bean(destroyMethod = "close")
    public UserProfileMaintenance userProfileMaintenance(
            UserProfileStore userProfileStore,
            JobLeases jobLeases,
            @Value("${payroll.memory.profile.enabled:false}") boolean enabled,
            @Value("${payroll.chat.turn-retention-days:90}") int retentionDays,
            @Value("${payroll.chat.turn-cleanup-interval-minutes:360}") int intervalMinutes,
            @Value("${payroll.node-role:all}") String nodeRole) {
        return new UserProfileMaintenance(
                userProfileStore,
                retentionDays,
                intervalMinutes,
                enabled && !"runtime".equals(nodeRole),
                jobLeases);
    }

    /** 自助接口服务：写操作按用户失效注入缓存，审计只落值哈希。 */
    @Bean
    public UserProfileAdminService userProfileAdminService(
            UserProfileStore userProfileStore,
            AuditService auditService,
            @Value("${payroll.memory.profile.enabled:false}") boolean enabled) {
        return new UserProfileAdminService(userProfileStore, auditService, enabled);
    }

    @Bean
    public JdbcAgentTeamStore agentTeamStore(AgentTeamMapper mapper) {
        return new JdbcAgentTeamStore(mapper);
    }

    @Bean
    public JdbcActionProposalStore actionProposalStore(ActionProposalMapper mapper) {
        return new JdbcActionProposalStore(mapper);
    }

    @Bean
    public ActionExecutor actionExecutor(ObjectProvider<ActionContributor> contributors) {
        Map<String, DefaultActionExecutor.LocalAction> actions = new LinkedHashMap<>();
        Map<String, String> permissions = new LinkedHashMap<>();
        contributors.orderedStream()
                .forEach(
                        contributor -> {
                            actions.putAll(contributor.localActions());
                            permissions.putAll(contributor.toolPermissions());
                        });
        // 请求确认没有服务端副作用：确认后把 followup 原样交回前端，由前端作为新一轮输入发送。
        actions.put(
                ConfirmationTools.REQUEST_CONFIRMATION,
                (params, userId) -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("status", "CONFIRMED");
                    result.put("followup", params.getOrDefault("followup", ""));
                    return result;
                });
        // 逐项选择同样没有副作用：把卡片问题与用户答案拼成下一轮用户输入。
        actions.put(
                QuestionTools.REQUEST_INPUT,
                (params, userId) -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("status", "CONFIRMED");
                    result.put("answers", params.getOrDefault("answers", Map.of()));
                    result.put("followup", QuestionTools.followupText(params));
                    return result;
                });
        return new DefaultActionExecutor(actions, permissions);
    }

    @Bean
    public ActionProposalService actionProposalService(
            JdbcChatStore chatStore,
            JdbcActionProposalStore actionProposalStore,
            ActionExecutor actionExecutor,
            AuditService auditService) {
        return new ActionProposalService(
                chatStore, actionProposalStore, actionExecutor, auditService);
    }

    @Bean
    public JdbcChatFeedbackStore chatFeedbackStore(ChatFeedbackMapper mapper) {
        return new JdbcChatFeedbackStore(mapper);
    }

    @Bean
    public ChatFeedbackService chatFeedbackService(
            JdbcChatStore chatStore, JdbcChatFeedbackStore feedbackStore) {
        return new ChatFeedbackService(chatStore, feedbackStore);
    }

    @Bean
    public TeamRunQueryService teamRunQueryService(
            JdbcAgentTeamStore teamStore,
            JdbcChatStore chatStore,
            ChatFeedbackService feedbackService) {
        return new TeamRunQueryService(teamStore, chatStore, feedbackService);
    }

    @Bean
    public AgentStatsService agentStatsService(
            JdbcAgentTeamStore teamStore,
            JdbcChatFeedbackStore feedbackStore,
            TeamSettings teamSettings,
            NacosAgentRegistry agentRegistry) {
        return new AgentStatsService(teamStore, feedbackStore, teamSettings, agentRegistry::list);
    }

    @Bean
    public TeamSettings teamSettings(
            @Value("${payroll.team.mode:OFF}") String mode,
            @Value("${payroll.team.retention-days:180}") int retentionDays,
            @Value("${payroll.team.stats-window-days:30}") int statsWindowDays,
            @Value("${payroll.team.shadow-sample-rate:0.15}") double shadowSampleRate,
            @Value("${payroll.team.active-user-ids:}") String activeUserIds,
            @Value("${payroll.team.active-session-ids:}") String activeSessionIds) {
        TeamMode parsed = TeamMode.from(mode);
        if (mode != null && !mode.isBlank() && !parsed.name().equalsIgnoreCase(mode.trim())) {
            log.warn("[动态团队] 未知模式 {}，按 OFF 处理", mode);
        }
        Set<Long> users = parseIds(activeUserIds, "active-user-ids");
        Set<Long> sessions = parseIds(activeSessionIds, "active-session-ids");
        log.info(
                "[动态团队] 模式：{}，ACTIVE 白名单：用户={}，会话={}",
                parsed,
                users.isEmpty() ? "全部" : users,
                sessions.isEmpty() ? "全部" : sessions);
        return new TeamSettings(
                parsed, retentionDays, statsWindowDays, shadowSampleRate, users, sessions);
    }

    private static Set<Long> parseIds(String value, String key) {
        Set<Long> ids = new LinkedHashSet<>();
        if (value == null || value.isBlank()) {
            return ids;
        }
        for (String part : value.split("[,;\\s]+")) {
            if (part.isBlank()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(part.trim()));
            } catch (NumberFormatException e) {
                log.warn("[动态团队] 忽略非法 {}：{}", key, part);
            }
        }
        return ids;
    }

    @Bean
    public ShadowReportService shadowReportService(
            JdbcAgentTeamStore agentTeamStore, TeamSettings teamSettings) {
        return new ShadowReportService(agentTeamStore, teamSettings);
    }

    @Bean
    public TeamAdminService teamAdminService(
            TeamSettings teamSettings, JdbcAgentTeamStore agentTeamStore) {
        return new TeamAdminService(teamSettings, agentTeamStore);
    }

    /**
     * 会话管理：chatFactory、影子与 ACTIVE 团队均由运行期提供；
     * Web 节点缺少这些 Bean 时只负责会话、轮次与消息，不执行模型。
     */
    @Bean(destroyMethod = "close")
    public ChatSessionManager chatSessionManager(
            JdbcChatStore chatStore,
            JdbcChatTurnStore chatTurnStore,
            ObjectProvider<PayrollChatFactory> chatFactoryProvider,
            VectorMemoryService memory,
            JdbcAgentTeamStore agentTeamStore,
            TeamSettings teamSettings,
            ObjectProvider<ShadowEvaluator> shadowProvider,
            ObjectProvider<ActiveTeamCoordinator> activeTeamProvider,
            TurnLeaseService turnLeaseService,
            TurnEventBus turnEventBus,
            AuditService auditService,
            @Value("${payroll.chat.cache-max-sessions:200}") int cacheMaxSessions,
            @Value("${payroll.chat.cache-idle-minutes:60}") int cacheIdleMinutes,
            @Value("${payroll.node-id:local}") String nodeId,
            @Value("${payroll.chat.turn-heartbeat-seconds:10}") int heartbeatSeconds,
            @Value("${payroll.chat.turn-max-minutes:30}") int turnMaxMinutes,
            @Value("${payroll.chat.turn-progress-timeout-seconds:300}")
                    int progressTimeoutSeconds,
            @Value("${payroll.chat.turn-retention-days:90}") int turnRetentionDays,
            @Value("${payroll.chat.turn-cleanup-interval-minutes:360}")
                    int turnCleanupIntervalMinutes,
            @Value("${payroll.chat.event-poller-threads:4}") int eventPollerThreads,
            SseFanoutSettings sseFanoutSettings,
            @Value("${payroll.chat.evict-interval-seconds:5}") int evictIntervalSeconds,
            @Value("${payroll.node-role:all}") String nodeRole) {
        return ChatSessionManager.builder(chatStore, chatFactoryProvider.getIfAvailable())
                .memory(memory)
                .runs(new StaticRunRecorder(agentTeamStore, teamSettings))
                .shadow(shadowProvider.getIfAvailable())
                .activeTeams(activeTeamProvider.getIfAvailable())
                .maxCachedChats(cacheMaxSessions)
                .cacheIdleMinutes(cacheIdleMinutes)
                .audit(auditService)
                .turnStore(chatTurnStore)
                .leases(turnLeaseService)
                .events(turnEventBus)
                .nodeId(nodeId)
                .heartbeatSeconds(heartbeatSeconds)
                .turnDeadlineMinutes(turnMaxMinutes)
                .progressTimeoutSeconds(progressTimeoutSeconds)
                // 清理只由 Web/all 节点执行，runtime 节点不重复扫库。
                .turnRetentionDays("runtime".equals(nodeRole) ? 0 : turnRetentionDays)
                .turnCleanupIntervalMinutes(turnCleanupIntervalMinutes)
                .eventPollerThreads(eventPollerThreads)
                .sseSettings(sseFanoutSettings)
                .evictIntervalSeconds(evictIntervalSeconds)
                .build();
    }

    @Bean
    public AuthService authService(
            JdbcAdminRepository adminRepository,
            PasswordEncoder passwordEncoder,
            @Value("${payroll.auth.enabled:true}") boolean authEnabled,
            @Value("${payroll.auth.force-password-change:true}") boolean forcePasswordChange) {
        return new AuthService(adminRepository, passwordEncoder, authEnabled, forcePasswordChange);
    }

    @Bean
    public JdbcAuditStore auditStore(AuditMapper auditMapper) {
        return new JdbcAuditStore(auditMapper);
    }

    @Bean
    public AuditService auditService(
            JdbcAuditStore auditStore,
            @Value("${payroll.audit.retention-days:180}") int retentionDays) {
        return new AuditService(auditStore, retentionDays);
    }

    /** 用量事实表：runtime 写入、Web 读取；同一份存储两端共享。 */
    @Bean
    public LlmUsageStore llmUsageStore(LlmUsageMapper llmUsageMapper) {
        return new JdbcLlmUsageStore(llmUsageMapper);
    }

    @Bean
    public LlmUsageService llmUsageService(LlmUsageStore llmUsageStore) {
        return new LlmUsageService(llmUsageStore);
    }

    /** 每用户每日 token 预算；0 表示不限，超限的新轮次直接 429。 */
    @Bean
    public TokenBudgetService tokenBudgetService(
            LlmUsageStore llmUsageStore,
            @Value("${payroll.usage.daily-token-budget:0}") long dailyTokenBudget) {
        return new TokenBudgetService(llmUsageStore, dailyTokenBudget);
    }

    /** 模型连接整份存 Nacos；Nacos 未启用时只提供环境变量派生的只读连接。 */
    @Bean
    public ModelConnectionRegistry modelConnectionRegistry(
            AdminWriteLock adminWriteLock, ConfigChangeBus configChangeBus) {
        return new ModelConnectionRegistry(
                NacosSkillSettings.fromEnvironment(), adminWriteLock, configChangeBus);
    }

    @Bean
    public ModelCredentialCipher modelCredentialCipher(
            @Value("${payroll.model.secret-key:}") String secretKey) {
        ModelCredentialCipher cipher = ModelCredentialCipher.fromValue(secretKey);
        if (cipher.available()) {
            log.info("[Model] 页面密钥加密已启用（payroll.model.secret-key / PAYROLL_SECRET_KEY 已配置）");
        } else {
            log.warn("[Model] 页面密钥加密不可用：{}，模型配置页只能使用环境变量密钥", cipher.unavailableReason());
        }
        return cipher;
    }

    @Bean
    public ModelCredentialStore modelCredentialStore(ModelCredentialMapper modelCredentialMapper) {
        return new ModelCredentialStore(modelCredentialMapper);
    }

    @Bean
    public ModelCredentialService modelCredentialService(
            ModelCredentialStore store, ModelCredentialCipher cipher) {
        return new ModelCredentialService(store, cipher);
    }

    /** 出网拒绝同时写审计：原始地址只保留主机，避免把查询串/凭证类片段带进审计库。 */
    @Bean
    public ModelOutboundPolicy modelOutboundPolicy(AuditService auditService) {
        return ModelOutboundPolicy.fromEnvironment()
                .withDenialSink(
                        (uri, reason) ->
                                auditService.recordFailure(
                                        "model.outbound.denied",
                                        "model_connection",
                                        uri.getHost() == null ? "" : uri.getHost(),
                                        403,
                                        reason));
    }

    /** 启动时按「凭证存在但连接不存在」清理孤儿并告警；Nacos 未启用时跳过，多副本由租约互斥。 */
    @Bean
    public ApplicationRunner modelCredentialCleanupRunner(
            ModelConnectionRegistry registry,
            ModelCredentialService credentials,
            JobLeases jobLeases) {
        return args -> {
            if (!registry.writable()) {
                return;
            }
            jobLeases.runIfAcquired(
                    "cleanup.model-credentials",
                    lease -> {
                        try {
                            Set<String> valid = new LinkedHashSet<>();
                            registry.connections().stream()
                                    .filter(connection -> !connection.envDerived())
                                    .map(connection -> connection.id())
                                    .forEach(valid::add);
                            int removed = credentials.cleanupOrphans(valid);
                            if (removed > 0) {
                                log.info("[Model] 启动时清理孤儿模型凭证 {} 条", removed);
                            }
                        } catch (RuntimeException e) {
                            log.warn("[Model] 清理孤儿模型凭证失败：{}", e.getMessage());
                        }
                    });
        };
    }

    /** 启动时清理超过保留期的审计日志，避免数据库无限增长；多副本由租约互斥。 */
    @Bean
    public ApplicationRunner auditRetentionRunner(AuditService auditService, JobLeases jobLeases) {
        return args ->
                jobLeases.runIfAcquired(
                        "retention.audit",
                        lease -> {
                            try {
                                int removed = auditService.purgeExpired();
                                if (removed > 0) {
                                    log.info(
                                            "[审计] 清理过期日志 {} 条（保留 {} 天）",
                                            removed,
                                            auditService.retentionDays());
                                }
                            } catch (RuntimeException e) {
                                log.warn("[审计] 清理过期日志失败：{}", e.getMessage());
                            }
                        });
    }

    /** 启动时清理孤儿与失联轮次；运行期由会话管理器的 60s 扫描继续兜底。 */
    @Bean
    public ApplicationRunner turnRecoveryRunner(
            ChatSessionManager chatSessionManager,
            JobLeases jobLeases,
            @Value("${payroll.chat.turn-heartbeat-seconds:10}") int heartbeatSeconds) {
        return args ->
                jobLeases.runIfAcquired(
                        "recovery.turns",
                        lease -> {
                            try {
                                int expired =
                                        chatSessionManager.expireStaleTurns(
                                                Duration.ofSeconds(
                                                        Math.max(30L, heartbeatSeconds * 3L)),
                                                "节点重启后清理失联轮次");
                                if (expired > 0) {
                                    log.info("[轮次] 启动时标记失联轮次 {} 条", expired);
                                }
                            } catch (RuntimeException e) {
                                log.warn("[轮次] 清理失联轮次失败：{}", e.getMessage());
                            }
                        });
    }

    /** 启动时软归档超过保留期的团队运行；节点与 trace 保留，供审计按 run_id 追溯。 */
    @Bean
    public ApplicationRunner teamRetentionRunner(
            JdbcAgentTeamStore teamStore, TeamSettings teamSettings, JobLeases jobLeases) {
        return args ->
                jobLeases.runIfAcquired(
                        "retention.team",
                        lease -> {
                            try {
                                int archived =
                                        teamStore.archiveExpired(teamSettings.retentionDays());
                                if (archived > 0) {
                                    log.info(
                                            "[动态团队] 归档过期运行 {} 条（保留 {} 天）",
                                            archived,
                                            teamSettings.retentionDays());
                                }
                            } catch (RuntimeException e) {
                                log.warn("[动态团队] 归档过期运行失败：{}", e.getMessage());
                            }
                        });
    }

    @Bean
    public ExcelImportService excelImportService(JdbcPayrollRepository repository) {
        return new ExcelImportService(repository);
    }

    /**
     * 流式对话线程池：SSE 与 runtime 内部执行都在独立线程中消费模型事件。
     *
     * <p>有界队列 + {@link ThreadPoolExecutor.AbortPolicy}：队列满时快速失败并返回 429，
     * 不用 CallerRunsPolicy，避免 SSE 请求线程被占住拖垮 Tomcat。
     */
    @Bean(name = "chatStreamExecutor", destroyMethod = "shutdown")
    public ExecutorService chatStreamExecutor(
            @Value("${payroll.chat.stream-threads:4}") int threads,
            @Value("${payroll.chat.stream-queue-capacity:32}") int queueCapacity) {
        int poolSize = Math.max(1, threads);
        int capacity = Math.max(1, queueCapacity);
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(
                        poolSize,
                        poolSize,
                        0L,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(capacity),
                        payrollThreadFactory("payroll-chat-stream"),
                        new ThreadPoolExecutor.AbortPolicy());
        ExecutorMetrics.bind("chat", executor);
        return executor;
    }

    private static ThreadFactory payrollThreadFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * SSE 尾随线程池：只承载订阅注册与事件转发，不执行模型或 runtime 提交。
     *
     * <p>纯续流请求也走这里，执行器线程只负责启动任务；队列满返回 429，语义是“订阅过多”。
     */
    @Bean(name = "sseTailExecutor", destroyMethod = "shutdown")
    public ExecutorService sseTailExecutor(
            @Value("${payroll.chat.sse-tail-threads:8}") int threads,
            @Value("${payroll.chat.sse-tail-queue-capacity:64}") int queueCapacity) {
        int poolSize = Math.max(1, threads);
        int capacity = Math.max(1, queueCapacity);
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(
                        poolSize,
                        poolSize,
                        0L,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(capacity),
                        payrollThreadFactory("payroll-sse-tail"),
                        new ThreadPoolExecutor.AbortPolicy());
        ExecutorMetrics.bind("tail", executor);
        return executor;
    }

    /**
     * SSE 写线程池：推送模式每条订阅串行排空，慢客户端不能占住 Tomcat 线程。
     *
     * <p>队列满直接拒绝；订阅侧把拒绝降级为 gap 并关闭通道，不重试。
     */
    @Bean(name = "sseWriterExecutor", destroyMethod = "shutdown")
    public ExecutorService sseWriterExecutor(
            @Value("${payroll.chat.sse.writer-threads:16}") int threads,
            @Value("${payroll.chat.sse.writer-queue:4096}") int queueCapacity) {
        int poolSize = Math.max(1, threads);
        int capacity = Math.max(1, queueCapacity);
        return new ThreadPoolExecutor(
                poolSize,
                poolSize,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                payrollThreadFactory("payroll-sse-writer"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 推送模式的订阅参数；写池与心跳/空闲/看门狗节拍集中在一处配置。 */
    @Bean
    public SseFanoutSettings sseFanoutSettings(
            @Qualifier("sseWriterExecutor") Executor sseWriterExecutor,
            @Value("${payroll.chat.sse.ping-seconds:15}") long pingSeconds,
            @Value("${payroll.chat.sse.idle-check-ms:10000}") long idleCheckMillis,
            @Value("${payroll.chat.sse.write-timeout-ms:5000}") long writeTimeoutMillis,
            @Value("${payroll.chat.sse.watchdog-tick-ms:1000}") long watchdogTickMillis,
            @Value("${payroll.chat.sse.subscriber-buffer:512}") int subscriberBuffer) {
        return new SseFanoutSettings(
                sseWriterExecutor,
                Math.max(1_000L, pingSeconds * 1_000L),
                Math.max(1_000L, idleCheckMillis),
                Math.max(1_000L, writeTimeoutMillis),
                Math.max(100L, watchdogTickMillis),
                subscriberBuffer);
    }

    /**
     * runtime 内部轮次执行池：与 Web 的对话执行隔离，避免同步接口排队挤占 SSE 提交。
     *
     * <p>队列满返回 429，由 runtime 内部接口回传 busy，失败语义与 Web 端一致。
     */
    @Bean(name = "runtimeTurnExecutor", destroyMethod = "shutdown")
    public ExecutorService runtimeTurnExecutor(
            @Value("${payroll.runtime.turn-threads:8}") int threads,
            @Value("${payroll.runtime.turn-queue-capacity:64}") int queueCapacity) {
        int poolSize = Math.max(1, threads);
        int capacity = Math.max(1, queueCapacity);
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(
                        poolSize,
                        poolSize,
                        0L,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(capacity),
                        payrollThreadFactory("payroll-runtime-turn"),
                        new ThreadPoolExecutor.AbortPolicy());
        ExecutorMetrics.bind("runtime", executor);
        return executor;
    }
}
