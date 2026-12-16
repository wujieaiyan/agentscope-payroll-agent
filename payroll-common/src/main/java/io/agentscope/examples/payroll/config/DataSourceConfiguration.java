package io.agentscope.examples.payroll.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 全仓唯一的数据库连接池（规格 M1）：Spring 持有 {@link HikariDataSource}，MyBatis、
 * 事务管理器与 {@link io.agentscope.examples.payroll.db.PayrollDatabase} 共用同一份连接来源。
 *
 * <p>运行时只支持 MySQL：URL 非 {@code jdbc:mysql:} 直接启动失败，错误信息只报配置键。
 * MySQL 驱动专属属性全部来自 MySQL 连接串语义。
 *
 * <p>池指标不在代码里手工注册：Boot 的 {@code DataSourcePoolMetricsAutoConfiguration}
 * 会给容器里的每个 {@code HikariDataSource} 装 Micrometer 追踪器，标签取 Hikari 的
 * {@code poolName}（与 Bean 名同为 {@code payroll-db}）。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PayrollDbProperties.class)
public class DataSourceConfiguration {

    /** 连接池 Bean 名与 Hikari poolName 保持一致，Prometheus 标签固定为 {@code pool="payroll-db"}。 */
    public static final String POOL_NAME = "payroll-db";

    @Bean(name = POOL_NAME, destroyMethod = "close")
    public HikariDataSource payrollDataSource(PayrollDbProperties properties) {
        String url = StartupGuard.requireMysqlUrl(properties.getUrl());
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(properties.getUser());
        config.setPassword(properties.getPassword());
        config.setPoolName(POOL_NAME);
        int maxPoolSize = Math.max(1, properties.getPoolSize());
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(Math.min(2, maxPoolSize));
        config.setConnectionTimeout(10_000);
        config.setIdleTimeout(600_000);
        config.setMaxLifetime(1_800_000);
        config.setAutoCommit(true);
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        config.addDataSourceProperty("useServerPrepStmts", "true");
        return new HikariDataSource(config);
    }
}
