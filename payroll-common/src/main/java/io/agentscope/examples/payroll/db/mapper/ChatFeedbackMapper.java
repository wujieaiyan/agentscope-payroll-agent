package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code chat_feedback} 的语句边界。tags_json 原样进出，JSON⇄List 的转换与 upsert 的
 * “先查后写”留在 store 层，Mapper 只关心单条 SQL。
 */
public interface ChatFeedbackMapper {

    ChatFeedbackRow find(@Param("messageId") long messageId, @Param("userId") long userId);

    List<ChatFeedbackRow> list(@Param("messageId") long messageId);

    List<ChatFeedbackRow> listSince(@Param("since") LocalDateTime since);

    Long findId(@Param("messageId") long messageId, @Param("userId") long userId);

    int insert(
            @Param("messageId") long messageId,
            @Param("sessionId") long sessionId,
            @Param("userId") long userId,
            @Param("rating") String rating,
            @Param("tagsJson") String tagsJson,
            @Param("comment") String comment,
            @Param("createdAt") LocalDateTime createdAt);

    int update(
            @Param("feedbackId") long feedbackId,
            @Param("rating") String rating,
            @Param("tagsJson") String tagsJson,
            @Param("comment") String comment);

    int deleteBySession(@Param("sessionId") long sessionId);

    record ChatFeedbackRow(
            long feedbackId,
            long messageId,
            long sessionId,
            long userId,
            String rating,
            String tagsJson,
            String comment,
            LocalDateTime createdAt) {}
}
