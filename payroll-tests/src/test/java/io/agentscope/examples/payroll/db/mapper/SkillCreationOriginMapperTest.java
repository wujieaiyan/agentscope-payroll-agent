package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.SkillCreationOriginMapper.OriginRow;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** SkillCreationOriginMapper 的边界：空表、created_by 可空、重复记录覆盖、created_at 由库时钟写。 */
@Tag("integration")
class SkillCreationOriginMapperTest {

    private PayrollDatabase database;
    private SkillCreationOriginMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("skill-creation-origin-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(SkillCreationOriginMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("空表返回空列表")
    void emptyTableReturnsEmptyList() {
        assertTrue(mapper.findAll().isEmpty());
    }

    @Test
    @DisplayName("首次写入带库时钟 created_at，所有列可读回")
    void insertPopulatesCreatedAt() {
        assertEquals(1, mapper.upsert("policy-check", "policy-note", "hr01"));

        OriginRow row = mapper.findAll().get(0);
        assertEquals("policy-check", row.skillId());
        assertEquals("policy-note", row.createdFrom());
        assertEquals("hr01", row.createdBy());
        assertNotNull(row.createdAt());
    }

    @Test
    @DisplayName("模板 ID 为空串保留，操作者为空时落 NULL 由 store 归一为空串")
    void nullableOperatorAndEmptyTemplateStored() {
        mapper.upsert("blank-template", "", null);

        OriginRow row = mapper.findAll().get(0);
        assertEquals("", row.createdFrom());
        assertNull(row.createdBy());
    }

    @Test
    @DisplayName("重复记录覆盖模板与操作者而不新增行")
    void upsertOverwritesAndKeepsSingleRow() {
        mapper.upsert("policy-check", "policy-note", "hr01");
        mapper.upsert("policy-check", "kb-qa-assistant", "hr02");

        List<OriginRow> all = mapper.findAll();
        assertEquals(1, all.size());
        assertEquals("kb-qa-assistant", all.get(0).createdFrom());
        assertEquals("hr02", all.get(0).createdBy());
        assertNotNull(all.get(0).createdAt());
    }

    @Test
    @DisplayName("findAll 按 skill_id 升序，delete 后读不到")
    void findAllIsOrderedAndDeleteRemoves() {
        mapper.upsert("zeta", "tpl", "hr01");
        mapper.upsert("alpha", "tpl", "hr01");

        assertEquals(List.of("alpha", "zeta"), mapper.findAll().stream()
                .map(OriginRow::skillId)
                .toList());

        assertEquals(1, mapper.delete("alpha"));
        assertEquals(0, mapper.delete("alpha"));
        assertEquals(1, mapper.findAll().size());
    }
}
