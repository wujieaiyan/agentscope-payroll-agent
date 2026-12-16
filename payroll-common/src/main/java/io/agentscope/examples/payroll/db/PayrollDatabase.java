package io.agentscope.examples.payroll.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.agentscope.examples.payroll.config.StartupGuard;
import io.agentscope.examples.payroll.db.support.DbMappers;
import io.micrometer.core.instrument.Metrics;
import java.util.Objects;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/**
 * 薪酬管理台数据库：运行时唯一支持 MySQL。
 *
 * <p>表结构由 Flyway 按 {@code classpath:db/migration/common} 版本化创建，首次启动由
 * {@link DemoDataSeeder} 写入演示数据；之后所有修改都以数据库为准。
 *
 * <p>连接串必须为 {@code jdbc:mysql:}，否则在建立连接池前直接失败且错误信息只报配置键。
 */
public final class PayrollDatabase {

    static final String MIGRATION_LOCATION = "classpath:db/migration/common";

    public static final String DEFAULT_URL =
            "jdbc:mysql://127.0.0.1:3306/payroll?useUnicode=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
                    + "&rewriteBatchedStatements=true";
    private static final String DEFAULT_USER = "payroll";
    private static final String DEFAULT_PASSWORD = "payroll";

    /** 测试与嵌入式场景的连接池名；容器里的池固定为 payroll-db。 */
    private static final String LOCAL_POOL_NAME = "payroll-local";

    private final DataSource dataSource;
    private final String url;
    /** 仅静态工厂自建的池需要由本类关闭；Spring 管理的池由容器负责。 */
    private final HikariDataSource ownedPool;

    private PayrollDatabase(DataSource dataSource, String url, HikariDataSource ownedPool) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.url = url;
        this.ownedPool = ownedPool;
    }

    /** Spring 装配：连接池由容器持有，这里只承担迁移与演示数据种子。 */
    public static PayrollDatabase fromDataSource(
            DataSource dataSource, String url, DemoDataSeeder seeder) {
        PayrollDatabase database = new PayrollDatabase(dataSource, normalize(url), null);
        database.initialize(Objects.requireNonNull(seeder, "seeder"));
        return database;
    }

    private static String normalize(String url) {
        String value = url == null || url.isBlank() ? DEFAULT_URL : url.trim();
        return StartupGuard.requireMysqlUrl(value);
    }

    /**
     * 静态工厂自建的池：测试库、CLI 与嵌入式脚本使用；容器内的唯一池由
     * {@code DataSourceConfiguration} 提供。
     */
    private static HikariDataSource createPool(
            String url, String user, String password, int poolSize) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setPoolName(LOCAL_POOL_NAME);
        int maxPoolSize = poolSize > 0 ? poolSize : envInt("PAYROLL_DB_POOL_SIZE", 16);
        config.setMaximumPoolSize(Math.max(1, maxPoolSize));
        // 测试库数量多且生命周期短，不预建连接。
        config.setMinimumIdle(0);
        config.setConnectionTimeout(10_000);
        config.setIdleTimeout(600_000);
        config.setMaxLifetime(1_800_000);
        config.setAutoCommit(true);
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        config.addDataSourceProperty("useServerPrepStmts", "true");
        config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(Metrics.globalRegistry));
        return new HikariDataSource(config);
    }

    private static int envInt(String name, int fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static PayrollDatabase openDefault() {
        String url = env("PAYROLL_DB_URL", DEFAULT_URL);
        String user = env("PAYROLL_DB_USER", DEFAULT_USER);
        String password = env("PAYROLL_DB_PASSWORD", DEFAULT_PASSWORD);
        return open(url, user, password);
    }

    public static PayrollDatabase open(String url, String user, String password) {
        return open(url, user, password, -1);
    }

    /** 按显式连接参数初始化数据库，供测试或嵌入式场景使用。 */
    public static PayrollDatabase open(String url, String user, String password, int poolSize) {
        String normalized = normalize(url);
        HikariDataSource pool =
                createPool(
                        normalized,
                        user == null || user.isBlank() ? DEFAULT_USER : user,
                        password == null ? DEFAULT_PASSWORD : password,
                        poolSize);
        try {
            PayrollDatabase database = new PayrollDatabase(pool, normalized, pool);
            database.initialize(DbMappers.forDatabase(database).demoDataSeeder());
            return database;
        } catch (RuntimeException e) {
            pool.close();
            throw e;
        }
    }

    /** 供装配自检使用：数据库背后的连接来源（Spring 池或静态工厂自建池）。 */
    public DataSource dataSource() {
        return dataSource;
    }

    public String url() {
        return url;
    }

    /** JVM 退出或 Spring 容器关闭时释放静态工厂自建的连接池；容器管理的池由容器关闭。 */
    public void close() {
        if (ownedPool != null) {
            ownedPool.close();
        }
    }

    private void initialize(DemoDataSeeder seeder) {
        migrate();
        try {
            seeder.seed();
        } catch (RuntimeException e) {
            throw new IllegalStateException("初始化 MySQL 数据库失败：" + e.getMessage(), e);
        }
    }

    private void migrate() {
        try {
            Flyway.configure()
                    .locations(MIGRATION_LOCATION)
                    .table("flyway_schema_history")
                    .dataSource(dataSource)
                    .load()
                    .migrate();
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                    "MySQL 表结构迁移失败：请确认目标库为空库或已由 Flyway 管理，"
                            + "且未手工修改过表结构。原始错误："
                            + e.getMessage(),
                    e);
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
