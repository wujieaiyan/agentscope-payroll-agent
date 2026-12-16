package io.agentscope.examples.payroll.db.support;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 测试侧 MySQL 库供给：每次调用建一个独立 schema，测试结束后关池并删库。
 *
 * <p>连接信息沿用工程里既有的 {@code PAYROLL_TEST_MYSQL_*} 契约（{@code DdlSyntaxTest} 同源）：
 * {@code PAYROLL_TEST_MYSQL_JDBC} 必须带一个库名（默认库），helper 只把库名换成
 * {@code payroll_t_<前缀>_<随机>} 来隔离用例。未配置时不是跳过而是直接失败：测试结论不允许
 * 依赖「本机恰好没有 MySQL」。
 *
 * <p>测试库由 {@code scripts/test-db-up.sh} 提供（一次性容器、tmpfs、只绑 127.0.0.1）。
 * 使用者需要 CREATE/DROP DATABASE 权限——容器里的测试账号满足，部门库的只读账号不满足，
 * 所以不要把它指向共享环境。
 *
 * <p>清理：{@link #openDatabase(String)} 打开的库会挂到当前线程，由
 * {@link MySqlTestDatabaseCleanupExtension} 在每条用例后关池并删 schema；Spring 测试用
 * {@link #createSchema(String)} 在静态初始化建库，类结束时调 {@link #dropSchema(String)}。
 * 进程退出兜底关闭/删除剩余对象，跑完全量套件不残留 {@code payroll_t_%} schema。
 */
public final class MySqlTestDatabase {

    public static final String URL_ENV = "PAYROLL_TEST_MYSQL_JDBC";
    public static final String USER_ENV = "PAYROLL_TEST_MYSQL_USER";
    public static final String PASSWORD_ENV = "PAYROLL_TEST_MYSQL_PASSWORD";

    private static final Logger LOGGER = LoggerFactory.getLogger(MySqlTestDatabase.class);
    private static final String JDBC_PREFIX = "jdbc:mysql://";
    private static final Pattern SCHEMA_NAME = Pattern.compile("[a-z0-9_]{1,64}");
    private static final int PREFIX_LIMIT = 24;
    /** 每个测试只跑单线程串行 SQL，池放到 2 足够；全量套件靠容器 max_connections=500 兜住。 */
    private static final int TEST_POOL_SIZE = 2;

    private static final ThreadLocal<List<Handle>> PENDING =
            ThreadLocal.withInitial(ArrayList::new);
    private static final Set<Handle> ACTIVE_HANDLES =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> ACTIVE_SCHEMAS = ConcurrentHashMap.newKeySet();
    private static final boolean SHUTDOWN_HOOK_REGISTERED = registerShutdownHook();

    private MySqlTestDatabase() {
    }

    /** 未配置时抛 {@link IllegalStateException}：测试库缺失即硬失败，不再允许跳过。 */
    public static Conf conf() {
        String url = env(URL_ENV, null);
        if (url == null || !url.startsWith(JDBC_PREFIX)) {
            throw new IllegalStateException(
                    "未配置 " + URL_ENV + "，MySQL 测试库不可用（无 MySQL 则测试失败）。"
                            + "先运行 scripts/test-db-up.sh，再 eval \"$(./scripts/test-db-up.sh --env)\"；"
                            + "该库需要 CREATE/DROP DATABASE 权限。");
        }
        int queryAt = url.indexOf('?');
        String head = queryAt < 0 ? url : url.substring(0, queryAt);
        String query = queryAt < 0 ? "" : url.substring(queryAt);
        int databaseSlash = head.indexOf('/', JDBC_PREFIX.length());
        String baseUrl = databaseSlash < 0 ? head : head.substring(0, databaseSlash);
        return new Conf(
                baseUrl, query, env(USER_ENV, "root"), env(PASSWORD_ENV, ""));
    }

    /** 建一个独立 schema，返回库名；失败时抛出可定位的异常（权限、端口、驱动）。 */
    public static String createSchema(String prefix) {
        Conf conf = conf();
        String schema = schemaName(prefix);
        try (Connection connection =
                        DriverManager.getConnection(conf.serverUrl(), conf.user(), conf.password());
                Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(30);
            statement.execute(
                    "CREATE DATABASE IF NOT EXISTS `" + schema + "`"
                            + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
            ACTIVE_SCHEMAS.add(schema);
            return schema;
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "创建 MySQL 测试 schema 失败：" + schema + "（需要 CREATE DATABASE 权限）", e);
        }
    }

    /** 组装指向指定 schema 的 JDBC URL，保留环境变量上的连接参数。 */
    public static String schemaUrl(String schema) {
        requireSchema(schema);
        Conf conf = conf();
        return conf.baseUrl() + "/" + schema + conf.query();
    }

    public static void dropSchema(String schema) {
        requireSchema(schema);
        Conf conf = conf();
        try (Connection connection =
                        DriverManager.getConnection(conf.serverUrl(), conf.user(), conf.password());
                Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(30);
            statement.execute("DROP DATABASE IF EXISTS `" + schema + "`");
            ACTIVE_SCHEMAS.remove(schema);
        } catch (SQLException e) {
            // 清理失败不覆盖用例结论，但会留下 schema，必须能被看到。
            LOGGER.warn("清理 MySQL 测试 schema 失败：{}", schema, e);
        }
    }

    /**
     * 建库并跑一遍共享 Flyway 迁移 + 演示数据种子，返回绑定该库的 {@link PayrollDatabase}。
     *
     * <p>调用方可用 try-with-resources 持有 {@link Handle}；初始化失败时删掉半成品 schema，
     * 避免下一次重试撞上半迁移状态。
     */
    public static Handle open(String prefix) {
        Conf conf = conf();
        String schema = createSchema(prefix);
        try {
            PayrollDatabase database =
                    PayrollDatabase.open(
                            conf.baseUrl() + "/" + schema + conf.query(),
                            conf.user(),
                            conf.password(),
                            TEST_POOL_SIZE);
            LOGGER.info("MySQL 测试库就绪：schema={}", schema);
            Handle handle = new Handle(database, schema);
            ACTIVE_HANDLES.add(handle);
            return handle;
        } catch (RuntimeException e) {
            dropSchema(schema);
            throw e;
        }
    }

    /**
     * 等价于 {@code open(prefix).database()}，但把 Handle 交给 JUnit 扩展在用例结束后清理。
     *
     * <p>测试里的字段初始化 / {@code @BeforeEach} 直接用这个入口，无需每处手写 close。
     */
    public static PayrollDatabase openDatabase(String prefix) {
        Handle handle = open(prefix);
        PENDING.get().add(handle);
        return handle.database();
    }

    /** JUnit 扩展在每条用例后调用：关掉本线程打开的池并删除 schema。 */
    static void cleanupCurrentThread() {
        List<Handle> handles = PENDING.get();
        if (handles.isEmpty()) {
            return;
        }
        List<Handle> snapshot = new ArrayList<>(handles);
        handles.clear();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            snapshot.get(i).close();
        }
    }

    private static boolean registerShutdownHook() {
        Runtime.getRuntime().addShutdownHook(new Thread(MySqlTestDatabase::cleanupAll, "mysql-test-cleanup"));
        return true;
    }

    private static void cleanupAll() {
        for (Handle handle : new ArrayList<>(ACTIVE_HANDLES)) {
            handle.close();
        }
        for (String schema : new ArrayList<>(ACTIVE_SCHEMAS)) {
            try {
                dropSchema(schema);
            } catch (RuntimeException e) {
                LOGGER.warn("退出时清理 MySQL 测试 schema 失败：{}", schema, e);
            }
        }
    }

    private static String schemaName(String prefix) {
        String normalized =
                prefix == null ? "" : prefix.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
        if (normalized.isEmpty()) {
            normalized = "t";
        }
        if (normalized.length() > PREFIX_LIMIT) {
            normalized = normalized.substring(0, PREFIX_LIMIT);
        }
        return "payroll_t_"
                + normalized
                + "_"
                + Long.toHexString(ThreadLocalRandom.current().nextLong());
    }

    private static void requireSchema(String schema) {
        if (schema == null || !SCHEMA_NAME.matcher(schema).matches()) {
            throw new IllegalArgumentException("非法 schema 名：" + schema);
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** 从环境 URL 拆出来的连接参数：baseUrl 不含库名，query 原样保留。 */
    public record Conf(String baseUrl, String query, String user, String password) {

        public String serverUrl() {
            return baseUrl + "/" + query;
        }
    }

    /** 一次测试库占用；{@link #close()} 关池后删 schema（幂等）。 */
    public static final class Handle implements AutoCloseable {

        private final PayrollDatabase database;
        private final String schema;
        private boolean closed;

        Handle(PayrollDatabase database, String schema) {
            this.database = database;
            this.schema = schema;
        }

        public PayrollDatabase database() {
            return database;
        }

        public String schema() {
            return schema;
        }

        public String url() {
            return schemaUrl(schema);
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            ACTIVE_HANDLES.remove(this);
            try {
                database.close();
            } finally {
                dropSchema(schema);
            }
        }
    }
}
