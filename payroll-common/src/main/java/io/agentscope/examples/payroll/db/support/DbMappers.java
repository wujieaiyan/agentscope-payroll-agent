package io.agentscope.examples.payroll.db.support;

import io.agentscope.examples.payroll.db.ChatAttachmentStore;
import io.agentscope.examples.payroll.db.ChatDataService;
import io.agentscope.examples.payroll.db.DemoDataSeeder;
import io.agentscope.examples.payroll.db.JdbcActionProposalStore;
import io.agentscope.examples.payroll.db.JdbcAgentTeamStore;
import io.agentscope.examples.payroll.db.JdbcApprovalStore;
import io.agentscope.examples.payroll.db.JdbcChatStore;
import io.agentscope.examples.payroll.db.JdbcChatTurnStore;
import io.agentscope.examples.payroll.db.JdbcPayrollRepository;
import io.agentscope.examples.payroll.db.JdbcPayrollRunStore;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.ActionProposalMapper;
import io.agentscope.examples.payroll.db.mapper.AgentTeamMapper;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper;
import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper;
import io.agentscope.examples.payroll.db.mapper.ChatFeedbackMapper;
import io.agentscope.examples.payroll.db.mapper.ChatMapper;
import io.agentscope.examples.payroll.db.mapper.ChatTurnMapper;
import io.agentscope.examples.payroll.db.mapper.DemoDataSeederMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper;
import io.agentscope.examples.payroll.db.mapper.SkillMapper;
import io.agentscope.examples.payroll.skill.SkillWriteDao;
import java.io.IOException;
import javax.sql.DataSource;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.JdbcType;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

/**
 * 非 Spring 入口（CLI、嵌入式脚本）的 MyBatis 装配：与 Boot 侧使用同一组配置项，
 * 并为带 {@code @Transactional} 的仓储包一层注解事务代理。
 *
 * <p>Spring 容器内的装配由 Boot 的 {@code SqlSessionFactory} 自动配置与
 * {@code PayrollCoreConfiguration#transactionManager} 负责，这里只服务
 * {@code PayrollServices.forDatabase} 这类没有容器的调用方。
 */
public final class DbMappers {

    private static final String MAPPER_LOCATIONS = "classpath*:mapper/**/*.xml";

    private final SqlSessionFactory sqlSessionFactory;
    private final SqlSessionTemplate template;
    private final PlatformTransactionManager transactionManager;

    private DbMappers(
            SqlSessionFactory sqlSessionFactory, PlatformTransactionManager transactionManager) {
        this.sqlSessionFactory = sqlSessionFactory;
        this.template = new SqlSessionTemplate(sqlSessionFactory);
        this.transactionManager = transactionManager;
    }

    public static DbMappers forDatabase(PayrollDatabase database) {
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(false);
        configuration.setJdbcTypeForNull(JdbcType.NULL);
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        configuration.setDefaultStatementTimeout(30);

        SqlSessionFactoryBean factoryBean = new SqlSessionFactoryBean();
        DataSource dataSource = java.util.Objects.requireNonNull(database, "database").dataSource();
        factoryBean.setDataSource(dataSource);
        factoryBean.setConfiguration(configuration);
        factoryBean.setPlugins(new MybatisMetricsInterceptor());
        try {
            factoryBean.setMapperLocations(load());
            SqlSessionFactory factory = factoryBean.getObject();
            PlatformTransactionManager transactionManager =
                    new DataSourceTransactionManager(dataSource);
            return new DbMappers(factory, transactionManager);
        } catch (IOException e) {
            throw new IllegalStateException("读取 Mapper XML 失败", e);
        } catch (Exception e) {
            throw new IllegalStateException("构建 SqlSessionFactory 失败", e);
        }
    }

    /** 接口未在 XML namespace 里登记时补登记，避免同一接口重复注册。 */
    public <T> T mapper(Class<T> type) {
        Configuration configuration = sqlSessionFactory.getConfiguration();
        if (!configuration.hasMapper(type)) {
            configuration.addMapper(type);
        }
        return template.getMapper(type);
    }

    /** 首次启动演示数据种子：静态工厂路径不带 Spring 容器，直接绑 Mapper 与事务模板。 */
    public DemoDataSeeder demoDataSeeder() {
        return new DemoDataSeeder(mapper(DemoDataSeederMapper.class), transactionManager);
    }

    /** 无容器场景的薪酬主数据仓储：Mapper 绑定留在装配层，调用方只拿仓储端口。 */
    public JdbcPayrollRepository payrollRepository() {
        return new JdbcPayrollRepository(mapper(PayrollRepositoryMapper.class));
    }

    public JdbcPayrollRunStore payrollRunStore() {
        return transactional(new JdbcPayrollRunStore(mapper(PayrollRunMapper.class)));
    }

    public JdbcApprovalStore approvalStore() {
        return transactional(new JdbcApprovalStore(mapper(ApprovalMapper.class)));
    }

    public JdbcAgentTeamStore agentTeamStore() {
        return transactional(new JdbcAgentTeamStore(mapper(AgentTeamMapper.class)));
    }

    public ChatAttachmentStore chatAttachmentStore() {
        return transactional(new ChatAttachmentStore(mapper(ChatAttachmentMapper.class)));
    }

    public JdbcChatTurnStore chatTurnStore() {
        return transactional(
                new JdbcChatTurnStore(mapper(ChatMapper.class), mapper(ChatTurnMapper.class)));
    }

    public ChatDataService chatDataService() {
        return transactional(
                new ChatDataService(
                        mapper(ChatMapper.class),
                        mapper(ChatTurnMapper.class),
                        mapper(ActionProposalMapper.class),
                        mapper(ChatAttachmentMapper.class),
                        mapper(AgentTeamMapper.class),
                        mapper(ChatFeedbackMapper.class)));
    }

    /** 对话主存储依赖附件与跨表清理；跨表清理与消息写入都走注解事务代理。 */
    public JdbcChatStore chatStore() {
        return transactional(
                new JdbcChatStore(
                        mapper(ChatMapper.class),
                        new JdbcActionProposalStore(mapper(ActionProposalMapper.class)),
                        chatAttachmentStore(),
                        chatDataService()));
    }

    /** 技能写路径：公开入口先把 blob 字节落盘，事务体只登记版本、清单与指针。 */
    public SkillWriteDao skillWriteDao() {
        return transactional(new SkillWriteDao(mapper(SkillMapper.class)));
    }

    /** 让仓储上的 {@code @Transactional} 在无容器场景同样生效；要求目标类可被 CGLIB 代理。 */
    public <T> T transactional(T target) {
        return transactional(target, transactionManager);
    }

    /** 供测试装配复用：事务管理器由调用方持有，代理语义与容器内 CGLIB 代理一致。 */
    @SuppressWarnings("unchecked")
    public static <T> T transactional(T target, PlatformTransactionManager transactionManager) {
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(
                new TransactionInterceptor(
                        transactionManager, new AnnotationTransactionAttributeSource()));
        return (T) proxy.getProxy(target.getClass().getClassLoader());
    }

    private static Resource[] load() throws IOException {
        return new PathMatchingResourcePatternResolver().getResources(MAPPER_LOCATIONS);
    }
}
