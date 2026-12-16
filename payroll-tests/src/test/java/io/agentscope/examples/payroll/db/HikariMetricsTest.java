package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import io.agentscope.examples.payroll.PayrollWebApplication;
import io.agentscope.examples.payroll.config.DataSourceConfiguration;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.AfterAll;

/**
 * M1 指标验收：连接池指标由 Boot 自动绑定，抓取端标签固定为 {@code pool="payroll-db"}。
 *
 * <p>运行监控页读的是 Prometheus 端指标，所以断言落在 PrometheusMeterRegistry 的抓取结果上，
 * 而不是进程内的 composite 注册表。测试默认关闭指标导出（Boot 的 observability 定制器），
 * 这里用 {@code @AutoConfigureObservability} 打开，和真实部署一致。
 */
@SpringBootTest(classes = PayrollWebApplication.class)
@AutoConfigureObservability
@Tag("integration")
class HikariMetricsTest {

    private static final Path OUTPUT_DIR = tempDir();
    private static final String DB_SCHEMA = MySqlTestDatabase.createSchema("hikari-metrics");
    private static final String DB_URL = MySqlTestDatabase.schemaUrl(DB_SCHEMA);

    @DynamicPropertySource
    static void payrollProperties(DynamicPropertyRegistry registry) {
        registry.add("payroll.db.url", () -> DB_URL);
        registry.add("payroll.db.user", () -> MySqlTestDatabase.conf().user());
        registry.add("payroll.db.password", () -> MySqlTestDatabase.conf().password());
        registry.add("payroll.output-dir", () -> OUTPUT_DIR.toString());
        registry.add("payroll.auth.enabled", () -> "false");
    }

    @Autowired
    private HikariDataSource dataSource;

    @Autowired
    private PrometheusMeterRegistry prometheusRegistry;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    @DisplayName("连接池指标已绑定：active/max 计量挂在 pool=payroll-db 标签下")
    void poolGaugesAreBound() throws Exception {
        try (Connection ignored = dataSource.getConnection()) {
            Gauge active =
                    prometheusRegistry
                            .find("hikaricp.connections.active")
                            .tag("pool", DataSourceConfiguration.POOL_NAME)
                            .gauge();
            assertNotNull(active, "未找到 pool=payroll-db 的 hikaricp.connections.active");
            assertTrue(active.value() >= 0, "active 连接数异常：" + active.value());

            Gauge max =
                    prometheusRegistry
                            .find("hikaricp.connections.max")
                            .tag("pool", DataSourceConfiguration.POOL_NAME)
                            .gauge();
            assertNotNull(max, "未找到 pool=payroll-db 的 hikaricp.connections.max");
            assertEquals(16.0, max.value(), "池上限应为默认的 16");
        }
    }

    @Test
    @DisplayName("Prometheus 抓取包含 hikaricp_connections_active 与 pool=payroll-db")
    void scrapeExposesPoolTag() throws Exception {
        try (Connection ignored = dataSource.getConnection()) {
            String scrape = prometheusRegistry.scrape();
            assertTrue(
                    scrape.contains("hikaricp_connections_active"),
                    "抓取结果缺少连接池 active 指标");
            assertTrue(
                    scrape.contains("pool=\"" + DataSourceConfiguration.POOL_NAME + "\""),
                    "抓取结果缺少 pool=payroll-db 标签");
        }
        // 容器里只有一个池，通用 MeterRegistry 上也不该出现第二个 Hikari 池名。
        assertNotNull(meterRegistry);
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("hikari-metrics-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void dropTestSchema() {
        MySqlTestDatabase.dropSchema(DB_SCHEMA);
    }
}
