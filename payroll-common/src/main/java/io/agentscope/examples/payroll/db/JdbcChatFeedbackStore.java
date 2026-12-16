package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.examples.payroll.db.mapper.ChatFeedbackMapper;
import io.agentscope.examples.payroll.db.mapper.ChatFeedbackMapper.ChatFeedbackRow;
import io.agentscope.examples.payroll.domain.ChatFeedback;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 助手消息反馈的仓储；message_id + user_id 唯一，重复提交更新原记录。 */
public class JdbcChatFeedbackStore {

    private final ChatFeedbackMapper mapper;

    public JdbcChatFeedbackStore(ChatFeedbackMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 先查存在性再决定 INSERT / UPDATE，两步必须同事务；READ_COMMITTED 保证两步之间可见性一致，
     * 唯一约束仍是并发重复提交的最后一道防线。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ChatFeedback upsert(
            long messageId,
            long sessionId,
            long userId,
            String rating,
            List<String> tags,
            String comment) {
        String tagsJson =
                tags == null || tags.isEmpty() ? null : JsonSupport.toJson(List.copyOf(tags));
        Long existing = mapper.findId(messageId, userId);
        if (existing == null) {
            mapper.insert(
                    messageId, sessionId, userId, rating, tagsJson, comment, LocalDateTime.now());
        } else {
            mapper.update(existing, rating, tagsJson, comment);
        }
        return find(messageId, userId).orElseThrow();
    }

    public Optional<ChatFeedback> find(long messageId, long userId) {
        return Optional.ofNullable(mapper.find(messageId, userId))
                .map(JdbcChatFeedbackStore::toDomain);
    }

    public List<ChatFeedback> list(long messageId) {
        List<ChatFeedbackRow> rows = mapper.list(messageId);
        List<ChatFeedback> feedback = new ArrayList<>(rows.size());
        for (ChatFeedbackRow row : rows) {
            feedback.add(toDomain(row));
        }
        return List.copyOf(feedback);
    }

    /** 统计窗口内的全部反馈，新的在前。 */
    public List<ChatFeedback> listSince(LocalDateTime since) {
        List<ChatFeedbackRow> rows = mapper.listSince(since);
        List<ChatFeedback> feedback = new ArrayList<>(rows.size());
        for (ChatFeedbackRow row : rows) {
            feedback.add(toDomain(row));
        }
        return List.copyOf(feedback);
    }

    public int deleteBySession(long sessionId) {
        return mapper.deleteBySession(sessionId);
    }

    private static ChatFeedback toDomain(ChatFeedbackRow row) {
        String tagsJson = row.tagsJson();
        List<String> tags =
                tagsJson == null || tagsJson.isBlank()
                        ? List.of()
                        : JsonSupport.fromJson(tagsJson, new TypeReference<List<String>>() {});
        return new ChatFeedback(
                row.feedbackId(),
                row.messageId(),
                row.sessionId(),
                row.userId(),
                row.rating(),
                tags,
                row.comment(),
                row.createdAt());
    }
}
