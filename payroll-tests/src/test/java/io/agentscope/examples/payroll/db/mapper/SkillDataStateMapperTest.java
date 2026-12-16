package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.SkillDataStateMapper.SkillDataStateRow;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** SkillDataStateMapper 的边界：空结果、可空 exit_code、时间列往返、LIMIT 0 与排序。 */
@Tag("integration")
class SkillDataStateMapperTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 13, 9, 30, 0);

    private PayrollDatabase database;
    private SkillDataStateMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("skill-data-state-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(SkillDataStateMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("无行时 find 返回 null、findAll 为空列表（store 侧转 Optional）")
    void emptyTableReturnsNothing() {
        assertNull(mapper.find("poetry-skill"));
        assertTrue(mapper.findAll().isEmpty());
        assertTrue(mapper.pendingBefore(BASE.plusDays(1), 10).isEmpty());
    }

    @Test
    @DisplayName("exit_code 为 NULL 可往返，时间列按毫秒往返")
    void nullableExitCodeAndTimestampsRoundTrip() {
        mapper.upsert("calc-skill", "UNKNOWN", 0L, null, 0L, 0L, "", BASE);
        mapper.upsert("poetry-skill", "READY", 4096L, 0, 1_000L, 2_000L, "初始化完成", BASE.plusSeconds(3));

        SkillDataStateRow calc = mapper.find("calc-skill");
        assertNull(calc.exitCode());
        assertEquals("", calc.message());
        assertEquals(BASE, calc.observedAt());

        SkillDataStateRow poetry = mapper.find("poetry-skill");
        assertEquals(0, poetry.exitCode());
        assertEquals(4096L, poetry.sizeBytes());
        assertEquals(1_000L, poetry.startedAt());
        assertEquals(2_000L, poetry.finishedAt());
        assertEquals("初始化完成", poetry.message());
        assertEquals(BASE.plusSeconds(3), poetry.observedAt());
    }

    @Test
    @DisplayName("同一技能重复 upsert 覆盖字段而不新增行")
    void upsertOverwritesRow() {
        mapper.upsert("poetry-skill", "INITIALIZING", 0L, null, 1_000L, 0L, "", BASE);
        mapper.upsert("poetry-skill", "READY", 512L, 0, 1_000L, 2_000L, "done", BASE.plusSeconds(2));

        List<SkillDataStateRow> all = mapper.findAll();
        assertEquals(1, all.size());
        assertEquals("READY", all.get(0).status());
        assertEquals(512L, all.get(0).sizeBytes());
        assertEquals(0, all.get(0).exitCode());
        assertEquals("done", all.get(0).message());
        assertEquals(BASE.plusSeconds(2), all.get(0).observedAt());
    }

    @Test
    @DisplayName("pendingBefore 只取非终态且观测早于截止时间，按观测时间升序")
    void pendingBeforeFiltersAndOrders() {
        mapper.upsert("initializing", "INITIALIZING", 0L, null, 0L, 0L, "", BASE);
        mapper.upsert("busy", "BUSY", 0L, null, 0L, 0L, "", BASE.plusSeconds(4));
        mapper.upsert("ready", "READY", 0L, 0, 0L, 0L, "", BASE);
        mapper.upsert("failed", "FAILED", 0L, 1, 0L, 0L, "", BASE);
        mapper.upsert("unknown", "UNKNOWN", 0L, null, 0L, 0L, "", BASE);

        List<String> due = mapper.pendingBefore(BASE.plusSeconds(3), 10).stream()
                .map(SkillDataStateRow::skillId)
                .toList();
        assertEquals(List.of("initializing"), due);

        List<String> ordered = mapper.pendingBefore(BASE.plusSeconds(5), 10).stream()
                .map(SkillDataStateRow::skillId)
                .toList();
        assertEquals(List.of("initializing", "busy"), ordered);
    }

    @Test
    @DisplayName("LIMIT 0 返回空列表而不是全表")
    void pendingBeforeZeroLimitReturnsEmpty() {
        mapper.upsert("initializing", "INITIALIZING", 0L, null, 0L, 0L, "", BASE);

        assertTrue(mapper.pendingBefore(BASE.plusSeconds(1), 0).isEmpty());
        assertEquals(1, mapper.pendingBefore(BASE.plusSeconds(1), 1).size());
    }

    @Test
    @DisplayName("findAll 按 skill_id 升序，delete 后读不到")
    void findAllIsOrderedAndDeleteRemoves() {
        mapper.upsert("zeta", "READY", 0L, 0, 0L, 0L, "", BASE);
        mapper.upsert("alpha", "READY", 0L, 0, 0L, 0L, "", BASE);

        assertEquals(List.of("alpha", "zeta"), mapper.findAll().stream()
                .map(SkillDataStateRow::skillId)
                .toList());

        assertEquals(1, mapper.delete("alpha"));
        assertEquals(0, mapper.delete("alpha"));
        assertNull(mapper.find("alpha"));
    }
}
