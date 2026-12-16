package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.DevArtifactMapper.ArtifactRow;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** DevArtifactMapper 的边界：空结果、自增主键回填、可空 diff_hash、版本顺序与唯一约束。 */
@Tag("integration")
class DevArtifactMapperTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 13, 9, 30);
    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "b".repeat(64);
    private static final String HASH_C = "c".repeat(64);

    private PayrollDatabase database;
    private DevArtifactMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("dev-artifact-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(DevArtifactMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    private DevArtifactInsert insert(
            String taskId, String type, int version, String diffHash, String contentHash, LocalDateTime at) {
        DevArtifactInsert insert =
                new DevArtifactInsert(
                        taskId,
                        type,
                        version,
                        "dev-agent",
                        "标题",
                        "内容-" + version,
                        contentHash,
                        diffHash,
                        contentHash.length(),
                        at);
        assertEquals(1, mapper.insert(insert));
        return insert;
    }

    @Test
    @DisplayName("无记录时 nextVersion 为 0，find / latest 返回 null，list / history 返回空集合")
    void emptyResults() {
        assertEquals(0, mapper.nextVersion("task-empty", "patch-backend"));
        assertNull(mapper.find("task-empty", "patch-backend", 1));
        assertNull(mapper.latest("task-empty", "patch-backend"));
        assertTrue(mapper.list("task-empty").isEmpty());
        assertTrue(mapper.history("task-empty", "patch-backend").isEmpty());
    }

    @Test
    @DisplayName("插入回填 artifact_id，diff_hash 可空且整行往返")
    void insertFillsGeneratedKeyAndNullableDiffHash() {
        DevArtifactInsert insert = insert("task-a", "test-report", 1, null, HASH_A, BASE);
        assertTrue(insert.getArtifactId() > 0);

        ArtifactRow row = mapper.find("task-a", "test-report", 1);
        assertNotNull(row);
        assertEquals(insert.getArtifactId(), row.artifactId());
        assertEquals("task-a", row.taskId());
        assertEquals("test-report", row.artifactType());
        assertEquals(1, row.version());
        assertEquals("dev-agent", row.owner());
        assertEquals("标题", row.title());
        assertEquals("内容-1", row.content());
        assertEquals(HASH_A, row.contentHash());
        assertNull(row.diffHash());
        assertEquals(HASH_A.length(), row.sizeBytes());
        assertEquals(BASE, row.createdAt());

        insert("task-a", "patch-backend", 1, HASH_B, HASH_C, BASE.plusMinutes(1));
        assertEquals(HASH_B, mapper.find("task-a", "patch-backend", 1).diffHash());
    }

    @Test
    @DisplayName("nextVersion 按任务与类型取最大版本，latest 取最高版本，history 升序")
    void versionsAreScopedPerTaskAndType() {
        insert("task-b", "patch-backend", 1, HASH_A, HASH_B, BASE);
        insert("task-b", "patch-backend", 2, HASH_C, HASH_A, BASE.plusMinutes(1));
        insert("task-b", "patch-frontend", 1, HASH_B, HASH_C, BASE.plusMinutes(2));

        assertEquals(2, mapper.nextVersion("task-b", "patch-backend"));
        assertEquals(1, mapper.nextVersion("task-b", "patch-frontend"));
        assertEquals(0, mapper.nextVersion("task-b", "patch-db"));

        assertEquals(2, mapper.latest("task-b", "patch-backend").version());
        assertEquals(
                List.of(1, 2),
                mapper.history("task-b", "patch-backend").stream().map(ArtifactRow::version).toList());
        assertEquals(
                List.of("patch-backend", "patch-backend", "patch-frontend"),
                mapper.list("task-b").stream().map(ArtifactRow::artifactType).toList());
    }

    @Test
    @DisplayName("同一任务同类型的重复版本抛 DuplicateKeyException")
    void duplicateVersionIsRejected() {
        insert("task-c", "patch-backend", 1, HASH_A, HASH_B, BASE);

        assertThrows(
                DuplicateKeyException.class,
                () -> insert("task-c", "patch-backend", 1, HASH_C, HASH_A, BASE.plusMinutes(1)));
    }
}
