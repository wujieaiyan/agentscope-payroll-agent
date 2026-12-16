package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariProxyConnection;
import io.agentscope.examples.payroll.PayrollWebApplication;
import io.agentscope.examples.payroll.config.DataSourceConfiguration;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.AfterAll;

/**
 * M1 硬约束：容器里只能有一个 Hikari 池，所有连接都从它获取。
 *
 * <p>第二个池一旦出现，事务、限流与「连接从哪来」的排查都会变成猜测；这条测试把
 * 「池唯一」和「连接确实来自池」固化成启动即失败。
 */
@SpringBootTest(classes = PayrollWebApplication.class)
@Tag("integration")
class HikariSinglePoolTest {

    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("hikari-single");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.output-dir", () -> Path.of("target", "hikari-single").toString());
        registry.add("payroll.auth.enabled", () -> "false");
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private PayrollDatabase database;

    @Test
    @DisplayName("容器内只有一个 HikariDataSource，且就是 PayrollDatabase 使用的连接来源")
    void onlyOneHikariDataSourceBean() {
        Map<String, HikariDataSource> pools = context.getBeansOfType(HikariDataSource.class);
        assertEquals(1, pools.size(), "连接池必须唯一，实际：" + pools.keySet());
        HikariDataSource pool = pools.values().iterator().next();
        assertEquals(DataSourceConfiguration.POOL_NAME, pool.getPoolName());
        assertSame(pool, database.dataSource());

        assertEquals(
                1,
                context.getBeansOfType(DataSource.class).size(),
                "DataSource Bean 也必须唯一");
    }

    @Test
    @DisplayName("PayrollDatabase.dataSource() 返回的连接确实是 Hikari 代理连接")
    void connectionComesFromPool() throws SQLException {
        try (Connection connection = database.dataSource().getConnection()) {
            // 用类型判定确认连接确实由 Hikari 池代理包装。
            assertInstanceOf(
                    HikariProxyConnection.class,
                    connection,
                    "连接不是从 Hikari 池取出的：" + connection.getClass());
        }
    }

    @Test
    @DisplayName("主源码不再用 DriverManager 建连")
    void driverManagerNotUsed() throws IOException {
        List<String> violations = new ArrayList<>();
        Path root = repositoryRoot();
        for (String module :
                List.of(
                        "payroll-common",
                        "payroll-backend",
                        "payroll-agent",
                        "payroll-parser",
                        "payroll-sandbox",
                        "payroll-protocol")) {
            Path sources = root.resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(sources)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(sources)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    String normalized = file.toString().replace('\\', '/');
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size(); i++) {
                        if (lines.get(i).contains("DriverManager.getConnection")) {
                            violations.add(normalized + ":" + (i + 1));
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), "主源码出现 DriverManager 建连：" + violations);
    }

    private static Path repositoryRoot() {
        Path directory = Path.of("").toAbsolutePath();
        while (directory != null) {
            if (Files.isDirectory(directory.resolve("payroll-common"))
                    && Files.isDirectory(directory.resolve("payroll-tests"))) {
                return directory;
            }
            directory = directory.getParent();
        }
        fail("找不到仓库根目录（需要同时包含 payroll-common 与 payroll-tests）");
        return null;
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
