package io.agentscope.examples.payroll.db.support;

import io.agentscope.examples.payroll.agent.AgentEvalRunStore;
import io.agentscope.examples.payroll.db.ChatAttachmentStore;
import io.agentscope.examples.payroll.db.ChatDataService;
import io.agentscope.examples.payroll.db.DevApprovalStore;
import io.agentscope.examples.payroll.db.DevArtifactStore;
import io.agentscope.examples.payroll.db.DevDeliveryStore;
import io.agentscope.examples.payroll.db.DevTaskStore;
import io.agentscope.examples.payroll.db.EmployeeBindingStore;
import io.agentscope.examples.payroll.db.JdbcActionProposalStore;
import io.agentscope.examples.payroll.db.JdbcAdminRepository;
import io.agentscope.examples.payroll.db.JdbcAgentTeamStore;
import io.agentscope.examples.payroll.db.JdbcApprovalStore;
import io.agentscope.examples.payroll.db.JdbcAuditStore;
import io.agentscope.examples.payroll.db.JdbcChatFeedbackStore;
import io.agentscope.examples.payroll.db.JdbcChatStore;
import io.agentscope.examples.payroll.db.JdbcChatTurnStore;
import io.agentscope.examples.payroll.db.JdbcLlmUsageStore;
import io.agentscope.examples.payroll.db.JdbcPayrollRepository;
import io.agentscope.examples.payroll.db.JdbcPayrollRunStore;
import io.agentscope.examples.payroll.db.JdbcUserProfileStore;
import io.agentscope.examples.payroll.db.JdbcAgentDefinitionRepository;
import io.agentscope.examples.payroll.db.JdbcAgentEvalRunStore;
import io.agentscope.examples.payroll.db.JobLeaseStore;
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
import io.agentscope.examples.payroll.db.mapper.DevApprovalMapper;
import io.agentscope.examples.payroll.db.mapper.DevArtifactMapper;
import io.agentscope.examples.payroll.db.mapper.DevDeliveryMapper;
import io.agentscope.examples.payroll.db.mapper.DevTaskMapper;
import io.agentscope.examples.payroll.db.mapper.EmployeeBindingMapper;
import io.agentscope.examples.payroll.db.mapper.HealthProbeMapper;
import io.agentscope.examples.payroll.db.mapper.JobLeaseMapper;
import io.agentscope.examples.payroll.db.mapper.KbChunkMapper;
import io.agentscope.examples.payroll.db.mapper.KbConfigMapper;
import io.agentscope.examples.payroll.db.mapper.KbDirectoryMapper;
import io.agentscope.examples.payroll.db.mapper.KbDocumentMapper;
import io.agentscope.examples.payroll.db.mapper.KbEsSyncMapper;
import io.agentscope.examples.payroll.db.mapper.KbFaqMapper;
import io.agentscope.examples.payroll.db.mapper.KbMemberMapper;
import io.agentscope.examples.payroll.db.mapper.KbSeriesMapper;
import io.agentscope.examples.payroll.db.mapper.KbTagMapper;
import io.agentscope.examples.payroll.db.mapper.KbTaskMapper;
import io.agentscope.examples.payroll.db.mapper.LlmUsageMapper;
import io.agentscope.examples.payroll.db.mapper.ModelCredentialMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper;
import io.agentscope.examples.payroll.db.mapper.PromptOverrideMapper;
import io.agentscope.examples.payroll.db.mapper.RetentionMapper;
import io.agentscope.examples.payroll.db.mapper.SkillCreationOriginMapper;
import io.agentscope.examples.payroll.db.mapper.SkillDataStateMapper;
import io.agentscope.examples.payroll.db.mapper.UserProfileMapper;
import io.agentscope.examples.payroll.kb.KbChunkStore;
import io.agentscope.examples.payroll.kb.KbConfigStore;
import io.agentscope.examples.payroll.kb.KbDirectoryStore;
import io.agentscope.examples.payroll.kb.KbDocumentStore;
import io.agentscope.examples.payroll.kb.KbEsSyncStore;
import io.agentscope.examples.payroll.kb.KbFaqStore;
import io.agentscope.examples.payroll.kb.KbMemberStore;
import io.agentscope.examples.payroll.kb.KbSeriesStore;
import io.agentscope.examples.payroll.kb.KbTagStore;
import io.agentscope.examples.payroll.kb.KbTaskStore;
import io.agentscope.examples.payroll.prompt.JdbcPromptOverrideStore;
import io.agentscope.examples.payroll.prompt.PromptOverrideStore;
import io.agentscope.examples.payroll.repository.AgentDefinitionRepository;
import io.agentscope.examples.payroll.retention.RetentionStore;
import io.agentscope.examples.payroll.skill.JdbcSkillCreationOriginStore;
import io.agentscope.examples.payroll.skill.JdbcSkillDataStateStore;
import java.io.IOException;
import java.util.Objects;
import javax.sql.DataSource;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.JdbcType;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 测试侧唯一的 MyBatis 装配入口（规格 §5.0.5）：一个测试里不再各自写 {@code SqlSessionFactory}，
 * 生产装配在 {@code PayrollCoreConfiguration}，这里只复用同一份 XML 与同一组配置项。
 *
 * <p>配置项刻意与 {@code application-common.yml} 的 {@code mybatis.configuration} 逐项对齐：
 * 测试若跑在一份不同的会话缓存/超时设置下，会掩盖生产侧才出现的行为差。
 */
public final class PayrollMappers {

    private static final String MAPPER_LOCATIONS = "classpath*:mapper/**/*.xml";

    private final SqlSessionFactory sqlSessionFactory;
    private final SqlSessionTemplate template;
    private final PlatformTransactionManager transactionManager;

    private PayrollMappers(
            SqlSessionFactory sqlSessionFactory, PlatformTransactionManager transactionManager) {
        this.sqlSessionFactory = sqlSessionFactory;
        this.template = new SqlSessionTemplate(sqlSessionFactory);
        this.transactionManager = transactionManager;
    }

    /** 为一份测试库建装配；库的生命周期由调用方持有，这里不关闭它。 */
    public static PayrollMappers forDatabase(PayrollDatabase database) {
        return forDatabase(requireDatabase(database).dataSource());
    }

    /** 测试传入已就绪的 DataSource（如 Hikari 池），直接用于 SqlSessionFactory 与事务管理器。 */
    public static PayrollMappers forDatabase(DataSource dataSource) {
        return build(dataSource, true, MAPPER_LOCATIONS);
    }

    /**
     * 生产 Mapper 全集 + 指定探针 XML：MySQL 闸门要同时用正式仓储与约束/upsert 夹具。
     * 不参与启动语句数断言——探针语句不属于生产集合。
     */
    public static PayrollMappers withProbes(PayrollDatabase database, String... probeLocations) {
        return withProbes(requireDatabase(database).dataSource(), probeLocations);
    }

    public static PayrollMappers withProbes(DataSource dataSource, String... probeLocations) {
        String[] locations = new String[probeLocations.length + 1];
        locations[0] = MAPPER_LOCATIONS;
        System.arraycopy(probeLocations, 0, locations, 1, probeLocations.length);
        return build(dataSource, false, locations);
    }

    /**
     * 只给异常映射探针用：加载指定的测试夹具 XML，且不参与启动语句数断言
     * （断言口径是生产 Mapper 集合，夹具不属于它）。
     */
    public static PayrollMappers forProbe(PayrollDatabase database, String... mapperLocations) {
        return forProbe(requireDatabase(database).dataSource(), mapperLocations);
    }

    public static PayrollMappers forProbe(DataSource dataSource, String... mapperLocations) {
        return build(dataSource, false, mapperLocations);
    }

    private static PayrollDatabase requireDatabase(PayrollDatabase database) {
        return Objects.requireNonNull(database, "database");
    }

    /** 取 Mapper：接口未在 XML namespace 里登记时补登记，避免测试为同一接口重复注册。 */
    public <T> T mapper(Class<T> type) {
        Configuration configuration = sqlSessionFactory.getConfiguration();
        if (!configuration.hasMapper(type)) {
            configuration.addMapper(type);
        }
        return template.getMapper(type);
    }

    public JdbcAuditStore auditStore() {
        return new JdbcAuditStore(mapper(AuditMapper.class));
    }

    public JdbcLlmUsageStore llmUsageStore() {
        return new JdbcLlmUsageStore(mapper(LlmUsageMapper.class));
    }

    public JobLeaseStore jobLeaseStore() {
        return new JobLeaseStore(mapper(JobLeaseMapper.class));
    }

    public ModelCredentialStore modelCredentialStore() {
        return new ModelCredentialStore(mapper(ModelCredentialMapper.class));
    }

    public JdbcChatFeedbackStore chatFeedbackStore() {
        return new JdbcChatFeedbackStore(mapper(ChatFeedbackMapper.class));
    }

    public JdbcActionProposalStore actionProposalStore() {
        return new JdbcActionProposalStore(mapper(ActionProposalMapper.class));
    }

    public JdbcChatStore chatStore() {
        return DbMappers.transactional(
                new JdbcChatStore(
                        mapper(ChatMapper.class),
                        actionProposalStore(),
                        chatAttachmentStore(),
                        chatDataService()),
                transactionManager);
    }

    public ChatMapper chatMapper() {
        return mapper(ChatMapper.class);
    }

    public ChatTurnMapper chatTurnMapper() {
        return mapper(ChatTurnMapper.class);
    }

    public JdbcChatTurnStore chatTurnStore() {
        return DbMappers.transactional(
                new JdbcChatTurnStore(mapper(ChatMapper.class), mapper(ChatTurnMapper.class)),
                transactionManager);
    }

    public ChatDataService chatDataService() {
        return DbMappers.transactional(
                new ChatDataService(
                        mapper(ChatMapper.class),
                        mapper(ChatTurnMapper.class),
                        mapper(ActionProposalMapper.class),
                        mapper(ChatAttachmentMapper.class),
                        mapper(AgentTeamMapper.class),
                        mapper(ChatFeedbackMapper.class)),
                transactionManager);
    }

    public JdbcSkillDataStateStore skillDataStateStore() {
        return new JdbcSkillDataStateStore(mapper(SkillDataStateMapper.class));
    }

    public JdbcSkillCreationOriginStore skillCreationOriginStore() {
        return new JdbcSkillCreationOriginStore(mapper(SkillCreationOriginMapper.class));
    }

    public DevTaskStore devTaskStore() {
        return new DevTaskStore(mapper(DevTaskMapper.class));
    }

    public DevArtifactStore devArtifactStore() {
        return new DevArtifactStore(mapper(DevArtifactMapper.class));
    }

    public DevDeliveryStore devDeliveryStore() {
        return new DevDeliveryStore(mapper(DevDeliveryMapper.class));
    }

    public DevApprovalStore devApprovalStore() {
        return new DevApprovalStore(mapper(DevApprovalMapper.class));
    }

    public RetentionStore retentionStore() {
        return new RetentionStore(mapper(RetentionMapper.class));
    }

    public AgentEvalRunStore agentEvalRunStore() {
        return new JdbcAgentEvalRunStore(mapper(AgentEvalRunMapper.class));
    }

    /** 带 {@code @Transactional} 的仓储走注解事务代理，并发用例才能命中真实行锁。 */
    public PromptOverrideStore promptOverrideStore() {
        return DbMappers.transactional(
                new JdbcPromptOverrideStore(mapper(PromptOverrideMapper.class)),
                transactionManager);
    }

    public AgentDefinitionRepository agentDefinitionRepository() {
        return DbMappers.transactional(
                new JdbcAgentDefinitionRepository(mapper(AgentDefinitionMapper.class)),
                transactionManager);
    }

    public HealthProbeMapper healthProbeMapper() {
        return mapper(HealthProbeMapper.class);
    }

    public JdbcAdminRepository adminRepository() {
        return DbMappers.transactional(
                new JdbcAdminRepository(mapper(AdminMapper.class)), transactionManager);
    }

    public JdbcUserProfileStore userProfileStore() {
        return DbMappers.transactional(
                new JdbcUserProfileStore(mapper(UserProfileMapper.class)), transactionManager);
    }

    public EmployeeBindingStore employeeBindingStore() {
        return DbMappers.transactional(
                new EmployeeBindingStore(mapper(EmployeeBindingMapper.class)), transactionManager);
    }

    public JdbcPayrollRepository payrollRepository() {
        return new JdbcPayrollRepository(mapper(PayrollRepositoryMapper.class));
    }

    public JdbcPayrollRunStore payrollRunStore() {
        return DbMappers.transactional(
                new JdbcPayrollRunStore(mapper(PayrollRunMapper.class)), transactionManager);
    }

    public JdbcApprovalStore approvalStore() {
        return DbMappers.transactional(
                new JdbcApprovalStore(mapper(ApprovalMapper.class)), transactionManager);
    }

    public JdbcAgentTeamStore agentTeamStore() {
        return DbMappers.transactional(
                new JdbcAgentTeamStore(mapper(AgentTeamMapper.class)), transactionManager);
    }

    public ChatAttachmentStore chatAttachmentStore() {
        return DbMappers.transactional(
                new ChatAttachmentStore(mapper(ChatAttachmentMapper.class)), transactionManager);
    }

    /** KB 层保持无事务语义，直接绑定 Mapper，不走事务代理。 */
    public KbSeriesStore kbSeriesStore() {
        return new KbSeriesStore(mapper(KbSeriesMapper.class));
    }

    public KbMemberStore kbMemberStore() {
        return new KbMemberStore(mapper(KbMemberMapper.class));
    }

    public KbConfigStore kbConfigStore() {
        return new KbConfigStore(mapper(KbConfigMapper.class));
    }

    public KbDirectoryStore kbDirectoryStore() {
        return new KbDirectoryStore(mapper(KbDirectoryMapper.class));
    }

    public KbTagStore kbTagStore() {
        return new KbTagStore(mapper(KbTagMapper.class));
    }

    public KbDocumentStore kbDocumentStore() {
        return new KbDocumentStore(mapper(KbDocumentMapper.class));
    }

    public KbChunkStore kbChunkStore() {
        return new KbChunkStore(mapper(KbChunkMapper.class));
    }

    public KbTaskStore kbTaskStore() {
        return new KbTaskStore(mapper(KbTaskMapper.class));
    }

    public KbEsSyncStore kbEsSyncStore() {
        return new KbEsSyncStore(mapper(KbEsSyncMapper.class));
    }

    public KbFaqStore kbFaqStore() {
        return new KbFaqStore(mapper(KbFaqMapper.class));
    }

    public SqlSessionFactory sqlSessionFactory() {
        return sqlSessionFactory;
    }

    /** 故障注入用例需要把被测对象包进与 SqlSessionFactory 同一 DataSource 的事务代理。 */
    public PlatformTransactionManager transactionManager() {
        return transactionManager;
    }

    public SqlSessionTemplate template() {
        return template;
    }

    private static PayrollMappers build(
            DataSource dataSource, boolean verifyStatements, String... mapperLocations) {
        Objects.requireNonNull(dataSource, "dataSource");
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(false);
        configuration.setJdbcTypeForNull(JdbcType.NULL);
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        configuration.setDefaultStatementTimeout(30);

        SqlSessionFactoryBean factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setConfiguration(configuration);
        // 与 Boot 侧一致：容器里的 Interceptor 会注册进 SqlSessionFactory，测试同样挂上以便量基线。
        factoryBean.setPlugins(new MybatisMetricsInterceptor());
        try {
            factoryBean.setMapperLocations(load(mapperLocations));
            SqlSessionFactory factory = factoryBean.getObject();
            if (verifyStatements) {
                // 与生产启动同一道断言：XML 漏加载在测试里也要当场炸，而不是等某个用例写出空表。
                new MappedStatementVerifier(factory);
            }
            return new PayrollMappers(
                    factory, new DataSourceTransactionManager(dataSource));
        } catch (IOException e) {
            throw new IllegalStateException("读取 Mapper XML 失败：" + String.join(",", mapperLocations), e);
        } catch (Exception e) {
            throw new IllegalStateException("构建测试 SqlSessionFactory 失败", e);
        }
    }

    private static Resource[] load(String... mapperLocations) throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = new Resource[0];
        for (String location : mapperLocations) {
            Resource[] found = resolver.getResources(location);
            Resource[] merged = new Resource[resources.length + found.length];
            System.arraycopy(resources, 0, merged, 0, resources.length);
            System.arraycopy(found, 0, merged, resources.length, found.length);
            resources = merged;
        }
        return resources;
    }
}