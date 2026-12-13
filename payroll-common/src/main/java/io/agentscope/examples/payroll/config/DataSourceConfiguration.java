package io.agentscope.examples.payroll.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 全仓唯一的数据库连接池（规格 M1）：Spring 持有 {@link HikariDataSource}，MyBatis、
 * 事务管理器与 {@link PayrollDatabase} 共用同一份连接来源。
 *
 * <p>H2 过渡期也走这个池；H2 必须先附加 {@code MODE=MySQL}，否则共享迁移脚本里的 MySQL
 * 语法无法执行。MySQL 驱动专属属性只在 MySQL URL 下追加，H2 驱动会把未知连接属性当作错误。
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
        String url = PayrollDatabase.mysqlCompatibleUrl(properties.getUrl());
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
        if (url.startsWith("jdbc:mysql:")) {
            config.addDataSourceProperty("cachePrepStmts", "true");
            config.addDataSourceProperty("prepStmtCacheSize", "250");
            config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
            config.addDataSourceProperty("useServerPrepStmts", "true");
        }
        return new HikariDataSource(config);
    }
}
