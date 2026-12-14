package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 对话附件元数据的读写；原文件与提取文本由附件服务管理。 */
public interface ChatAttachmentMapper {

    record AttachmentRow(
            long attachmentId,
            long sessionId,
            long userId,
            Long messageId,
            String name,
            String ext,
            long sizeBytes,
            String storageKey,
            int textChars,
            String status,
            String error,
            int progress,
            String extractionMeta,
            LocalDateTime createdAt) {}

    record RefRow(
            long attachmentId,
            Long messageId,
            String name,
            String ext,
            long sizeBytes,
            String status,
            int textChars,
            String error,
            int progress,
            String extractionMeta) {}

    /** 插入参数载体：record 不可变，自增主键 {@code attachmentId} 回填到这里。 */
    final class AttachmentInsert {

        private final long sessionId;
        private final long userId;
        private final String name;
        private final String ext;
        private final long sizeBytes;
        private final String storageKey;
        private final String status;
        private final LocalDateTime createdAt;
        private Long attachmentId;

        public AttachmentInsert(
                long sessionId,
                long userId,
                String name,
                String ext,
                long sizeBytes,
                String storageKey,
                String status,
                LocalDateTime createdAt) {
            this.sessionId = sessionId;
            this.userId = userId;
            this.name = name;
            this.ext = ext;
            this.sizeBytes = sizeBytes;
            this.storageKey = storageKey;
            this.status = status;
            this.createdAt = createdAt;
        }

        public long getSessionId() {
            return sessionId;
        }

        public long getUserId() {
            return userId;
        }

        public String getName() {
            return name;
        }

        public String getExt() {
            return ext;
        }

        public long getSizeBytes() {
            return sizeBytes;
        }

        public String getStorageKey() {
            return storageKey;
        }

        public String getStatus() {
            return status;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public Long getAttachmentId() {
            return attachmentId;
        }

        public void setAttachmentId(Long attachmentId) {
            this.attachmentId = attachmentId;
        }

        public long attachmentId() {
            return attachmentId == null ? 0L : attachmentId;
        }
    }

    void insert(AttachmentInsert row);

    int markReady(
            @Param("sessionId") long sessionId,
            @Param("attachmentId") long attachmentId,
            @Param("status") String status,
            @Param("textChars") int textChars,
            @Param("extractionMeta") String extractionMeta);

    int markParsing(
            @Param("sessionId") long sessionId,
            @Param("attachmentId") long attachmentId,
            @Param("status") String status);

    int updateProgress(
            @Param("sessionId") long sessionId,
            @Param("attachmentId") long attachmentId,
            @Param("progress") int progress,
            @Param("status") String status);

    int markFailed(
            @Param("sessionId") long sessionId,
            @Param("attachmentId") long attachmentId,
            @Param("status") String status,
            @Param("error") String error,
            @Param("extractionMeta") String extractionMeta);

    AttachmentRow find(
            @Param("sessionId") long sessionId, @Param("attachmentId") long attachmentId);

    List<AttachmentRow> findByStatus(
            @Param("status") String status, @Param("limit") int limit);

    List<AttachmentRow> pending(
            @Param("sessionId") long sessionId, @Param("userId") long userId);

    int countPending(@Param("sessionId") long sessionId);

    int bindOne(
            @Param("sessionId") long sessionId,
            @Param("userId") long userId,
            @Param("attachmentId") long attachmentId,
            @Param("messageId") long messageId,
            @Param("status") String status);

    int deletePending(
            @Param("sessionId") long sessionId,
            @Param("userId") long userId,
            @Param("attachmentId") long attachmentId);

    List<RefRow> refsByMessage(@Param("sessionId") long sessionId);

    List<RefRow> refs(
            @Param("sessionId") long sessionId, @Param("messageId") long messageId);

    int deleteBySession(@Param("sessionId") long sessionId);
}
