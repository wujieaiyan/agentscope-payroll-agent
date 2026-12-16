package io.agentscope.examples.payroll.db.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.ChatFeedbackMapper.ChatFeedbackRow;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/** ChatFeedbackMapper 的边界：空结果、唯一约束异常类型、可空列与时间列精度。 */
@Tag("integration")
class ChatFeedbackMapperTest {

    private PayrollDatabase database;
    private ChatFeedbackMapper mapper;

    @BeforeEach
    void setUp() {
        database = MySqlTestDatabase.openDatabase("chat-feedback-mapper-" + System.nanoTime());
        mapper = PayrollMappers.forDatabase(database).mapper(ChatFeedbackMapper.class);
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("无记录时 find / findId 返回 null，list / listSince 返回空集合")
    void emptyResults() {
        assertNull(mapper.find(1L, 2L));
        assertNull(mapper.findId(1L, 2L));
        assertTrue(mapper.list(1L).isEmpty());
        assertTrue(mapper.listSince(LocalDateTime.now().minusDays(1)).isEmpty());
    }

    @Test
    @DisplayName("tags_json / comment 可空，created_at 按秒精度往返（MySQL TIMESTAMP 默认精度）")
    void insertRoundTripsNullableColumnsAndTimestamp() {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        mapper.insert(10L, 20L, 30L, "UP", null, null, now);

        ChatFeedbackRow row = mapper.find(10L, 30L);
        assertNotNull(row);
        assertEquals(20L, row.sessionId());
        assertEquals("UP", row.rating());
        assertNull(row.tagsJson());
        assertNull(row.comment());
        assertEquals(now, row.createdAt());
        assertEquals(row.feedbackId(), mapper.findId(10L, 30L));
    }

    @Test
    @DisplayName("同一用户对同一消息重复插入抛 DuplicateKeyException，不看 SQLState")
    void duplicateUserMessageIsRejected() {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        mapper.insert(11L, 21L, 31L, "UP", null, null, now);

        assertThrows(
                DuplicateKeyException.class,
                () -> mapper.insert(11L, 22L, 31L, "DOWN", "[\"SLOW\"]", "慢", now));
    }

    @Test
    @DisplayName("update 只按 feedback_id 改写内容，未知 id 影响 0 行")
    void updateRewritesContentById() {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        mapper.insert(12L, 22L, 32L, "UP", null, null, now);
        long id = mapper.findId(12L, 32L);

        assertEquals(1, mapper.update(id, "DOWN", "[\"WRONG_AMOUNT\"]", "金额不对"));
        ChatFeedbackRow row = mapper.find(12L, 32L);
        assertEquals("DOWN", row.rating());
        assertEquals("[\"WRONG_AMOUNT\"]", row.tagsJson());
        assertEquals("金额不对", row.comment());
        assertEquals(0, mapper.update(id + 1000, "UP", null, null));
    }

    @Test
    @DisplayName("list 按 feedback_id 升序，listSince 过滤早于水位且倒序返回")
    void listOrderingAndSinceFilter() {
        LocalDateTime older = LocalDateTime.now().minusHours(1).truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime newer = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        mapper.insert(13L, 23L, 33L, "UP", null, null, older);
        mapper.insert(13L, 23L, 34L, "DOWN", null, null, newer);

        List<ChatFeedbackRow> all = mapper.list(13L);
        assertEquals(2, all.size());
        assertEquals(33L, all.get(0).userId());
        assertEquals(34L, all.get(1).userId());

        List<ChatFeedbackRow> since = mapper.listSince(older.plusMinutes(1));
        assertEquals(1, since.size());
        assertEquals(34L, since.get(0).userId());
    }

    @Test
    @DisplayName("deleteBySession 只删本会话反馈")
    void deleteBySessionIsScoped() {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        mapper.insert(14L, 24L, 35L, "UP", null, null, now);
        mapper.insert(15L, 25L, 36L, "UP", null, null, now);

        assertEquals(1, mapper.deleteBySession(24L));
        assertTrue(mapper.list(14L).isEmpty());
        assertEquals(1, mapper.list(15L).size());
    }
}
