package io.agentscope.examples.payroll.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.agentscope.examples.payroll.config.DeploymentMode;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.memory.VectorMemoryService;
import io.agentscope.examples.payroll.skill.JdbcSkillStore;
import io.agentscope.examples.payroll.skill.LocalDiskSkillBlobStore;
import io.agentscope.examples.payroll.skill.NacosSkillRegistry;
import io.agentscope.examples.payroll.skill.NacosSkillSettings;
import io.agentscope.examples.payroll.skill.SkillFileSettings;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class RuntimeHealthServiceTest {

    @Test
    @DisplayName("组件快照只含状态，未配置的技能来源/Redis/ES 报 SKIPPED")
    void reportsComponentsWithoutAddresses() {
        PayrollDatabase database = PayrollDatabase.inMemory("health-up-" + System.nanoTime());
        RuntimeHealthService service =
                new RuntimeHealthService(
                        database,
                        new RedisHealthProbe(null, DeploymentMode.SINGLE, null),
                        DeploymentMode.SINGLE,
                        disabledSkills(),
                        VectorMemoryService.disabled(),
                        300);

        RuntimeHealthService.Report report = service.snapshot();

        assertEquals(RuntimeHealthService.UP, report.status());
        assertFalse(report.down());
        assertEquals(
                Map.of("db", "UP", "redis", "SKIPPED", "skills", "SKIPPED", "es", "SKIPPED"),
                report.components());
        String text = report.components().toString();
        assertFalse(text.contains("jdbc"), text);
        assertFalse(text.contains("http"), text);
        assertFalse(text.contains("sa"), text);
    }

    @Test
    @DisplayName("DB 不可用整体 DOWN，调用方应返回 503")
    void databaseFailureMarksOverallDown() throws Exception {
        // 连接统一由 DataSource 提供，让取连直接失败即可模拟库不可达。
        DataSource unreachable = mock(DataSource.class);
        org.mockito.Mockito.when(unreachable.getConnection())
                .thenThrow(new SQLException("模拟库不可达"));
        PayrollDatabase database = databaseOver(unreachable);
        RuntimeHealthService service =
                new RuntimeHealthService(
                        database,
                        new RedisHealthProbe(null, DeploymentMode.SINGLE, null),
                        DeploymentMode.SINGLE,
                        disabledSkills(),
                        VectorMemoryService.disabled(),
                        300);

        RuntimeHealthService.Report report = service.snapshot();

        assertEquals("DOWN", report.components().get("db"));
        assertTrue(report.down());
        assertEquals(RuntimeHealthService.DOWN, report.status());
    }

    @Test
    @DisplayName("cluster 下 Redis 不可达整体 503，single 下只降级")
    void redisFailureFollowsDeploymentMode() {
        RedisHealthProbe clusterProbe = mockProbe(DeploymentMode.CLUSTER);
        try {
            RuntimeHealthService cluster = service(clusterProbe, DeploymentMode.CLUSTER);
            RuntimeHealthService.Report report = cluster.snapshot();
            assertEquals("DOWN", report.components().get("redis"));
            assertTrue(report.down());
            assertEquals(RuntimeHealthService.DOWN, report.status());
        } finally {
            clusterProbe.close();
        }

        RedisHealthProbe singleProbe = mockProbe(DeploymentMode.SINGLE);
        try {
            RuntimeHealthService single = service(singleProbe, DeploymentMode.SINGLE);
            RuntimeHealthService.Report report = single.snapshot();
            assertEquals("DEGRADED", report.components().get("redis"));
            assertFalse(report.down());
            assertEquals(RuntimeHealthService.DEGRADED, report.status());
        } finally {
            singleProbe.close();
        }
    }

    @Test
    @DisplayName("技能来源超过新鲜度窗口只报 DEGRADED，不摘流")
    void staleSkillsOnlyDegrades() throws Exception {
        NacosSkillRegistry skills = enabledSkills();
        setLastSuccessfulListAt(skills, System.currentTimeMillis() - 600_000L);
        RuntimeHealthService service =
                new RuntimeHealthService(
                        PayrollDatabase.inMemory("health-skills-" + System.nanoTime()),
                        new RedisHealthProbe(null, DeploymentMode.SINGLE, null),
                        DeploymentMode.SINGLE,
                        skills,
                        VectorMemoryService.disabled(),
                        300);

        RuntimeHealthService.Report report = service.snapshot();

        assertEquals("DOWN", report.components().get("skills"));
        assertFalse(report.down());
        assertEquals(RuntimeHealthService.DEGRADED, report.status());
    }

    @Test
    @DisplayName("db 源的 skills 组件键与 Nacos 源同一个，未列过报 UNKNOWN")
    void dbSourceDrivesTheSameComponentKey() {
        JdbcSkillStore skills =
                new JdbcSkillStore(
                        PayrollDatabase.inMemory("health-db-skills-" + System.nanoTime()),
                        new LocalDiskSkillBlobStore(
                                "./target/health-skill-blobs", 1024 * 1024),
                        SkillFileSettings.defaults());
        RuntimeHealthService service =
                new RuntimeHealthService(
                        PayrollDatabase.inMemory("health-db-skills2-" + System.nanoTime()),
                        new RedisHealthProbe(null, DeploymentMode.SINGLE, null),
                        DeploymentMode.SINGLE,
                        skills,
                        VectorMemoryService.disabled(),
                        300);

        assertEquals(
                RuntimeHealthService.UNKNOWN,
                service.snapshot().components().get("skills"),
                "还没成功列过技能目录，不能假装新鲜");
        skills.list();
        assertEquals(RuntimeHealthService.UP, service.snapshot().components().get("skills"));
    }

    private RuntimeHealthService service(RedisHealthProbe probe, DeploymentMode mode) {
        return new RuntimeHealthService(
                PayrollDatabase.inMemory("health-redis-" + System.nanoTime()),
                probe,
                mode,
                disabledSkills(),
                VectorMemoryService.disabled(),
                300);
    }

    /** Redis 不可达时：mock 模板调用即抛出，探针保持 reachable=false。 */
    private static RedisHealthProbe mockProbe(DeploymentMode mode) {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        org.mockito.Mockito.when(template.opsForValue())
                .thenThrow(new IllegalStateException("Redis 不可达"));
        return new RedisHealthProbe(template, mode, null);
    }

    private static NacosSkillRegistry disabledSkills() {
        return new NacosSkillRegistry(
                new NacosSkillSettings(
                        false,
                        "http://127.0.0.1:8848",
                        "payroll-agent",
                        "",
                        "",
                        "",
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(60)));
    }

    private static NacosSkillRegistry enabledSkills() {
        return new NacosSkillRegistry(
                new NacosSkillSettings(
                        true,
                        "http://127.0.0.1:8848",
                        "payroll-agent",
                        "",
                        "",
                        "",
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(60)));
    }

    /** 绕过初始化，仅为健康探测造一个取连即失败的实例。 */
    private static PayrollDatabase databaseOver(DataSource dataSource) throws Exception {
        Constructor<PayrollDatabase> constructor =
                PayrollDatabase.class.getDeclaredConstructor(
                        DataSource.class, String.class, HikariDataSource.class);
        constructor.setAccessible(true);
        return constructor.newInstance(dataSource, "jdbc:h2:mem:health-missing", null);
    }

    private static void setLastSuccessfulListAt(NacosSkillRegistry registry, long value)
            throws Exception {
        Field field = NacosSkillRegistry.class.getDeclaredField("lastSuccessfulListAt");
        field.setAccessible(true);
        field.setLong(registry, value);
    }
}
