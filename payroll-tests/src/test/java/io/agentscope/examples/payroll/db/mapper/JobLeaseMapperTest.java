package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.examples.payroll.db.JobLeaseStore.LeaseRow;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** JobLeaseMapper 的边界：空结果、主键冲突异常类型、时间列精度与 TTL 现算。 */
@Tag("integration")
class JobLeaseMapperTest {

    private static final String JOB = "mapper.boundary";

    private PayrollDatabase database;
    private JobLeaseMapper mapper;
    private PayrollMappers mappers;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("job-lease-mapper-" + System.nanoTime());
        mappers = PayrollMappers.forDatabase(database);
        mapper = mappers.mapper(JobLeaseMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("无行时 find 返回 null（store 侧转成 Optional.empty）")
    void missingRowReturnsNull() {
        assertNull(mapper.find(JOB));
    }

    @Test
    @DisplayName("主键冲突翻译为 DataIntegrityViolationException，不再看 SQLState")
    void duplicateInsertIsTranslated() {
        mapper.insert(JOB, "node-a", 120);
        assertThrows(DataIntegrityViolationException.class, () -> mapper.insert(JOB, "node-b", 120));
    }

    @Test
    @DisplayName("未过期时 takeover 影响 0 行，过期后接管成功")
    void takeoverOnlyAffectsExpiredRows() {
        mapper.insert(JOB, "node-a", 120);
        assertEquals(0, mapper.takeover(JOB, "node-b", 120));
        assertEquals("node-a", mapper.find(JOB).owner());

        mapper.release(JOB, "node-a");
        assertEquals(1, mapper.takeover(JOB, "node-b", 120));
        assertEquals("node-b", mapper.find(JOB).owner());
    }

    @Test
    @DisplayName("时间列按秒往返，expires_at 由数据库时钟按 TTL 现算")
    void timestampsRoundTripAndTtlIsExact() {
        mapper.insert(JOB, "node-a", 90);
        LeaseRow row = mapper.find(JOB);

        // 两列都由同一条语句的数据库时钟现算：差值精确等于 TTL，不受 JVM 时钟影响。
        assertEquals(90, Duration.between(row.acquiredAt(), row.expiresAt()).getSeconds());
        assertEquals(1, mapper.renew(JOB, "node-a", 90));
        assertEquals(0, mapper.renew(JOB, "node-b", 90), "owner 不匹配时不续租");
    }
}
