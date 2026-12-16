package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.sql.Connection;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class PayrollDatabasePoolTest {

    private static final String LOCAL_POOL = "payroll-local";

    private PayrollDatabase database;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("pool-" + System.nanoTime());
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("dataSource() 给出的连接可用，非事务路径保持 autoCommit")
    void dataSourceConnectionsUsable() throws SQLException {
        try (Connection connection = database.dataSource().getConnection()) {
            assertFalse(connection.isClosed());
            assertTrue(connection.getAutoCommit(), "非事务路径不得改写 autoCommit");
        }
    }

    @Test
    @DisplayName("每次 getConnection 计入 Hikari acquire 计数")
    void countsAcquisitions() throws SQLException {
        Timer timer =
                Metrics.globalRegistry
                        .find("hikaricp.connections.acquire")
                        .tag("pool", LOCAL_POOL)
                        .timer();
        assertTrue(timer != null, "静态工厂连接池应注册 Hikari acquire 计时器");
        double before = timer.count();
        try (Connection ignored = database.dataSource().getConnection();
                Connection ignored2 = database.dataSource().getConnection()) {
            assertEquals(before + 2, timer.count(), 0.0);
        }
    }

    @Test
    @DisplayName("静态工厂连接池使用 payroll-local 名称，与容器池可区分")
    void usesLocalHikariPool() {
        assertInstanceOf(HikariDataSource.class, database.dataSource());
        assertEquals(LOCAL_POOL, ((HikariDataSource) database.dataSource()).getPoolName());
    }

    @Test
    @DisplayName("非 MySQL 连接串在建池前被拒绝，错误信息不回显 URL")
    void rejectsNonMysqlUrl() {
        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> PayrollDatabase.open("jdbc:postgresql://127.0.0.1:5432/pool-test", "u", "p"));
        assertTrue(error.getMessage().contains("jdbc:mysql:"));
        assertFalse(error.getMessage().contains("jdbc:postgresql://127.0.0.1:5432/pool-test"));
    }
}
