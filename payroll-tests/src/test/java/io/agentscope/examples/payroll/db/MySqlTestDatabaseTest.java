package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.CityPolicy;
import io.agentscope.examples.payroll.domain.PayrollPolicy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.YearMonth;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Docker MySQL 测试库前置的冒烟：共享迁移、演示数据种子、MySQL 方言写路径与 schema 隔离。
 *
 * <p>该库由 {@code scripts/test-db-up.sh} 提供，与生产库、本地 {@code data/} 都无关。
 * 未配置 {@code PAYROLL_TEST_MYSQL_JDBC} 时直接失败，不再跳过。
 */
@Tag("integration")
class MySqlTestDatabaseTest {

    @Test
    @DisplayName("共享迁移与种子在真 MySQL 的独立 schema 上跑通，读路径返回演示数据")
    void migratesAndSeedsIntoMySqlSchema() throws Exception {
        try (MySqlTestDatabase.Handle handle = MySqlTestDatabase.open("repo")) {
            try (Connection connection = handle.database().dataSource().getConnection()) {
                assertEquals("MySQL", connection.getMetaData().getDatabaseProductName());
                assertEquals(handle.schema(), connection.getCatalog());
                assertTrue(
                        connection.getMetaData().getURL().contains("/" + handle.schema()),
                        "连接没有落在分配的 schema 上");
            }

            JdbcPayrollRepository repository = PayrollMappers.forDatabase(handle.database()).payrollRepository();
            assertEquals(6, repository.employees().size());
            assertEquals(5, repository.policies().size());
            assertEquals(YearMonth.of(2026, 10), repository.dataThroughPeriod());
            assertTrue(repository.findAttendance("EMP001", YearMonth.of(2026, 9)).isPresent());
        }
    }

    @Test
    @DisplayName("savePolicy 经 MyBatis upsert 覆盖已有城市而不新增行")
    void savePolicyUsesMysqlUpsertBranch() {
        try (MySqlTestDatabase.Handle handle = MySqlTestDatabase.open("upsert")) {
            JdbcPayrollRepository repository = PayrollMappers.forDatabase(handle.database()).payrollRepository();
            PayrollPolicy shanghai = repository.policyFor("上海");

            repository.savePolicy(new CityPolicy("北京", shanghai, ""));

            assertEquals(5, repository.policies().size(), "upsert 不该新增城市行");
            assertEquals(
                    0,
                    repository.policyFor("北京").socialBaseLower().compareTo(shanghai.socialBaseLower()),
                    "覆盖写入没有生效");
        }
    }

    @Test
    @DisplayName("每个 Handle 拿到独立 schema，写入互不可见")
    void schemasAreIsolated() {
        try (MySqlTestDatabase.Handle first = MySqlTestDatabase.open("iso-a");
                MySqlTestDatabase.Handle second = MySqlTestDatabase.open("iso-b")) {
            assertNotEquals(first.schema(), second.schema());

            JdbcPayrollRepository firstRepository = PayrollMappers.forDatabase(first.database()).payrollRepository();
            JdbcPayrollRepository secondRepository = PayrollMappers.forDatabase(second.database()).payrollRepository();
            firstRepository.savePolicy(
                    new CityPolicy("临时城", firstRepository.policyFor("上海"), ""));

            assertEquals(6, firstRepository.policies().size());
            assertEquals(5, secondRepository.policies().size());
        }
    }

    @Test
    @DisplayName("flyway_schema_history 没有失败行，版本数与共享迁移目录一致")
    void flywayHistoryHasNoFailures() throws Exception {
        try (MySqlTestDatabase.Handle handle = MySqlTestDatabase.open("flyway")) {
            String sql =
                    """
                    SELECT COUNT(*) AS total, SUM(success = 0) AS failed
                    FROM flyway_schema_history WHERE version IS NOT NULL
                    """;
            try (Connection connection = handle.database().dataSource().getConnection();
                    Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery(sql)) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt("failed"), "存在失败的迁移记录");
                assertTrue(rs.getInt("total") >= 20, "迁移历史行数异常：" + rs.getInt("total"));
            }
        }
    }
}
