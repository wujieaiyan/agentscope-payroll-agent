package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper;
import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper.AttachmentInsert;
import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper.AttachmentRow;
import io.agentscope.examples.payroll.db.mapper.ChatAttachmentMapper.RefRow;
import io.agentscope.examples.payroll.domain.ChatAttachment;
import io.agentscope.examples.payroll.domain.ChatAttachmentRef;
import io.agentscope.examples.payroll.domain.ExtractionMeta;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 对话附件元数据；原文件与提取文本由 Web 层的附件服务管理。 */
public class ChatAttachmentStore {

    private final ChatAttachmentMapper mapper;

    public ChatAttachmentStore(ChatAttachmentMapper mapper) {
        this.mapper = mapper;
    }

    public ChatAttachment create(
            long sessionId,
            long userId,
            String name,
            String ext,
            long sizeBytes,
            String storageKey) {
        AttachmentInsert insert =
                new AttachmentInsert(
                        sessionId,
                        userId,
                        name,
                        ext,
                        sizeBytes,
                        storageKey,
                        ChatAttachment.STATUS_PARSING,
                        LocalDateTime.now());
        try {
            mapper.insert(insert);
        } catch (DataAccessException e) {
            throw new IllegalStateException("登记附件失败：" + e.getMessage(), e);
        }
        return find(sessionId, insert.attachmentId()).orElseThrow();
    }

    public void markReady(
            long sessionId, long attachmentId, int textChars, ExtractionMeta meta) {
        try {
            mapper.markReady(
                    sessionId,
                    attachmentId,
                    ChatAttachment.STATUS_READY,
                    textChars,
                    meta == null ? null : JsonSupport.toJson(meta));
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新附件状态失败：" + e.getMessage(), e);
        }
    }

    /** 重新识别：清空上次结果并回到异步中间态。 */
    public void markParsing(long sessionId, long attachmentId) {
        try {
            mapper.markParsing(sessionId, attachmentId, ChatAttachment.STATUS_PARSING);
        } catch (DataAccessException e) {
            throw new IllegalStateException("重置附件状态失败：" + e.getMessage(), e);
        }
    }

    public void updateProgress(long sessionId, long attachmentId, int progress) {
        int bounded = Math.max(0, Math.min(100, progress));
        try {
            mapper.updateProgress(
                    sessionId, attachmentId, bounded, ChatAttachment.STATUS_PARSING);
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新附件进度失败：" + e.getMessage(), e);
        }
    }

    public void markFailed(long sessionId, long attachmentId, String error) {
        markFailed(sessionId, attachmentId, error, null);
    }

    public void markFailed(
            long sessionId, long attachmentId, String error, ExtractionMeta meta) {
        String message = error == null ? "解析失败" : error;
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        try {
            mapper.markFailed(
                    sessionId,
                    attachmentId,
                    ChatAttachment.STATUS_FAILED,
                    message,
                    meta == null ? null : JsonSupport.toJson(meta));
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新附件状态失败：" + e.getMessage(), e);
        }
    }

    public Optional<ChatAttachment> find(long sessionId, long attachmentId) {
        try {
            return Optional.ofNullable(mapper.find(sessionId, attachmentId))
                    .map(ChatAttachmentStore::toAttachment);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询附件失败：" + e.getMessage(), e);
        }
    }

    /** 启动恢复与运维排查：按状态跨会话取附件。 */
    public List<ChatAttachment> findByStatus(String status, int limit) {
        try {
            return mapper.findByStatus(status, Math.max(1, limit)).stream()
                    .map(ChatAttachmentStore::toAttachment)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("按状态查询附件失败：" + e.getMessage(), e);
        }
    }

    /** 会话内尚未发送的附件，按上传顺序返回。 */
    public List<ChatAttachment> pending(long sessionId, long userId) {
        try {
            return mapper.pending(sessionId, userId).stream()
                    .map(ChatAttachmentStore::toAttachment)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询待发送附件失败：" + e.getMessage(), e);
        }
    }

    public int countPending(long sessionId) {
        try {
            return mapper.countPending(sessionId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计待发送附件失败：" + e.getMessage(), e);
        }
    }

    /** 把待发送附件绑定到用户消息；只绑定仍未被占用的 READY 附件。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int bind(long sessionId, long userId, List<Long> attachmentIds, long messageId) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return 0;
        }
        int bound = 0;
        try {
            for (long attachmentId : attachmentIds) {
                bound +=
                        mapper.bindOne(
                                sessionId,
                                userId,
                                attachmentId,
                                messageId,
                                ChatAttachment.STATUS_READY);
            }
        } catch (DataAccessException e) {
            throw new IllegalStateException("绑定附件失败：" + e.getMessage(), e);
        }
        return bound;
    }

    public void deletePending(long sessionId, long userId, long attachmentId) {
        try {
            mapper.deletePending(sessionId, userId, attachmentId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除附件失败：" + e.getMessage(), e);
        }
    }

    /** 消息展示用的附件引用，按消息 ID 分组，避免逐条查询。 */
    public Map<Long, List<ChatAttachmentRef>> refsByMessage(long sessionId) {
        try {
            Map<Long, List<ChatAttachmentRef>> grouped = new HashMap<>();
            for (RefRow row : mapper.refsByMessage(sessionId)) {
                grouped.computeIfAbsent(row.messageId(), key -> new ArrayList<>())
                        .add(toRef(row, null));
            }
            return grouped;
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询消息附件失败：" + e.getMessage(), e);
        }
    }

    public List<ChatAttachmentRef> refs(long sessionId, long messageId) {
        try {
            List<ChatAttachmentRef> refs = new ArrayList<>();
            for (RefRow row : mapper.refs(sessionId, messageId)) {
                refs.add(toRef(row, readMeta(row.extractionMeta())));
            }
            return List.copyOf(refs);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询消息附件失败：" + e.getMessage(), e);
        }
    }

    /** 待发送附件的归属校验；不存在与越权统一返回同一提示。 */
    public ChatAttachment require(long sessionId, long attachmentId) {
        return find(sessionId, attachmentId)
                .orElseThrow(() -> new PayrollException("附件不存在或无权访问"));
    }

    private static ChatAttachment toAttachment(AttachmentRow row) {
        return new ChatAttachment(
                row.attachmentId(),
                row.sessionId(),
                row.userId(),
                row.messageId() == null ? 0L : row.messageId(),
                row.name(),
                row.ext(),
                row.sizeBytes(),
                row.storageKey(),
                row.textChars(),
                row.status(),
                row.error(),
                row.progress(),
                readMeta(row.extractionMeta()),
                row.createdAt());
    }

    private static ChatAttachmentRef toRef(RefRow row, ExtractionMeta meta) {
        return new ChatAttachmentRef(
                row.attachmentId(),
                row.name(),
                row.ext(),
                row.sizeBytes(),
                row.status(),
                row.textChars(),
                row.error(),
                row.progress(),
                meta);
    }

    /** 历史数据或人工改库可能留下非法 JSON，展示链路不应因此整体失败。 */
    private static ExtractionMeta readMeta(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JsonSupport.fromJson(json, ExtractionMeta.class);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
