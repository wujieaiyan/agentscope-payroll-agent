package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.ModelCredentialStore.Credential;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** ModelCredentialMapper 的边界：空结果、可空时间列、upsert 保留创建信息、列表与删除。 */
@Tag("integration")
class ModelCredentialMapperTest {

    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 1, 2, 3, 4, 5);

    private PayrollDatabase database;
    private ModelCredentialMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("model-cred-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(ModelCredentialMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("无记录时 find 返回 null，delete 影响 0 行")
    void missingRecordReturnsNull() {
        assertNull(mapper.find("absent"));
        assertEquals(0, mapper.delete("absent"));
    }

    @Test
    @DisplayName("last_used_at 初始可空，touchUsed 后写入")
    void lastUsedAtIsNullableUntilTouched() {
        mapper.upsert("cred-conn", "conn", "cipher", "nonce", 1, "admin", CREATED);
        Credential stored = mapper.find("conn");
        assertNull(stored.lastUsedAt());

        LocalDateTime touched = CREATED.plusHours(1);
        assertEquals(1, mapper.touchUsed("conn", touched));
        assertEquals(touched, mapper.find("conn").lastUsedAt());
    }

    @Test
    @DisplayName("同连接重复 upsert 走 UPDATE 分支，保留 createdAt/createdBy")
    void upsertKeepsCreationInfo() {
        mapper.upsert("cred-conn", "conn", "cipher-1", "nonce-1", 1, "admin", CREATED);
        LocalDateTime updated = CREATED.plusMinutes(5);
        mapper.upsert("cred-conn", "conn", "cipher-2", "nonce-2", 2, "other", updated);

        Credential stored = mapper.find("conn");
        assertEquals("cipher-2", stored.ciphertext());
        assertEquals(2, stored.keyVersion());
        assertEquals("admin", stored.createdBy(), "created_by 只在首次写入时落库");
        assertEquals(CREATED, stored.createdAt(), "created_at 不随重复保存变化");
        assertEquals(updated, stored.updatedAt());
        assertNotEquals(stored.createdAt(), stored.updatedAt());
    }

    @Test
    @DisplayName("列表返回全部连接 id")
    void listReturnsAllConnectionIds() {
        mapper.upsert("cred-a", "a", "c1", "n1", 1, "op", CREATED);
        mapper.upsert("cred-b", "b", "c2", "n2", 1, "op", CREATED);

        List<String> ids = mapper.listConnectionIds();
        assertEquals(2, ids.size());
        assertTrue(ids.containsAll(List.of("a", "b")));
    }
}
