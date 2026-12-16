package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 用户工作偏好条目与认领式抽取凭证的读写。
 *
 * <p>词表校验、分类归一化与指纹算法留在 {@code JdbcUserProfileStore}；这里只做列级读写。
 */
public interface UserProfileMapper {

    record ItemRow(
            long itemId,
            long userId,
            String category,
            String itemKey,
            String itemValue,
            double confidence,
            String source,
            String sourceTurnId,
            String evidence,
            String status,
            int injectedCount,
            LocalDateTime lastInjectedAt,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {}

    record RevisionRow(LocalDateTime lastAt, int total) {}

    record CursorRow(LocalDateTime startedAt, String turnId) {}

    record TurnRow(String turnId, long userId, LocalDateTime startedAt, String content) {}

    record ExtractionRow(
            long extractionId,
            long userId,
            String targetTurnId,
            String status,
            int attempts,
            String detail,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {}

    record ExtractionStateRow(String status, int attempts, LocalDateTime updatedAt) {}

    /** 条目 INSERT 的自增主键回填载体。 */
    class ItemInsert {
        private long itemId;
        private final long userId;
        private final String category;
        private final String itemKey;
        private final String itemValue;
        private final double confidence;
        private final String source;
        private final String sourceTurnId;
        private final String evidence;
        private final String status;
        private final LocalDateTime createdAt;
        private final LocalDateTime updatedAt;

        public ItemInsert(
                long userId,
                String category,
                String itemKey,
                String itemValue,
                double confidence,
                String source,
                String sourceTurnId,
                String evidence,
                String status,
                LocalDateTime createdAt,
                LocalDateTime updatedAt) {
            this.userId = userId;
            this.category = category;
            this.itemKey = itemKey;
            this.itemValue = itemValue;
            this.confidence = confidence;
            this.source = source;
            this.sourceTurnId = sourceTurnId;
            this.evidence = evidence;
            this.status = status;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public long getItemId() {
            return itemId;
        }

        public void setItemId(long itemId) {
            this.itemId = itemId;
        }

        public long getUserId() {
            return userId;
        }

        public String getCategory() {
            return category;
        }

        public String getItemKey() {
            return itemKey;
        }

        public String getItemValue() {
            return itemValue;
        }

        public double getConfidence() {
            return confidence;
        }

        public String getSource() {
            return source;
        }

        public String getSourceTurnId() {
            return sourceTurnId;
        }

        public String getEvidence() {
            return evidence;
        }

        public String getStatus() {
            return status;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }
    }

    List<ItemRow> items(
            @Param("userId") long userId, @Param("includeInactive") boolean includeInactive);

    List<ItemRow> active(@Param("userId") long userId, @Param("limit") int limit);

    RevisionRow revision(@Param("userId") long userId);

    ItemRow item(@Param("itemId") long itemId, @Param("userId") long userId);

    Long findIdByKey(
            @Param("userId") long userId,
            @Param("category") String category,
            @Param("itemKey") String itemKey);

    int insertItem(ItemInsert row);

    int updateItem(
            @Param("userId") long userId,
            @Param("category") String category,
            @Param("itemKey") String itemKey,
            @Param("itemValue") String itemValue,
            @Param("confidence") double confidence,
            @Param("source") String source,
            @Param("sourceTurnId") String sourceTurnId,
            @Param("evidence") String evidence,
            @Param("status") String status,
            @Param("manual") boolean manual,
            @Param("now") LocalDateTime now);

    int updateStatus(
            @Param("itemId") long itemId,
            @Param("userId") long userId,
            @Param("status") String status,
            @Param("now") LocalDateTime now);

    int delete(@Param("itemId") long itemId, @Param("userId") long userId);

    int deleteAll(@Param("userId") long userId);

    int touchInjected(
            @Param("userId") long userId,
            @Param("itemIds") List<Long> itemIds,
            @Param("now") LocalDateTime now);

    int deleteExtractions(@Param("userId") long userId);

    List<String> departmentNames();

    List<String> allDepartmentNames();

    List<String> cities();

    CursorRow cursor(@Param("userId") long userId);

    List<TurnRow> window(
            @Param("userId") long userId,
            @Param("cursorStartedAt") LocalDateTime cursorStartedAt,
            @Param("cursorTurnId") String cursorTurnId,
            @Param("limit") int limit);

    int insertExtraction(
            @Param("userId") long userId,
            @Param("targetTurnId") String targetTurnId,
            @Param("now") LocalDateTime now);

    ExtractionRow extraction(
            @Param("userId") long userId, @Param("targetTurnId") String targetTurnId);

    ExtractionStateRow extractionState(
            @Param("userId") long userId, @Param("targetTurnId") String targetTurnId);

    int takeoverClaimed(
            @Param("userId") long userId,
            @Param("targetTurnId") String targetTurnId,
            @Param("now") LocalDateTime now,
            @Param("guardBefore") LocalDateTime guardBefore);

    int takeoverFailed(
            @Param("userId") long userId,
            @Param("targetTurnId") String targetTurnId,
            @Param("now") LocalDateTime now,
            @Param("guardBefore") LocalDateTime guardBefore);

    int skipFailed(
            @Param("userId") long userId,
            @Param("targetTurnId") String targetTurnId,
            @Param("now") LocalDateTime now);

    int markDone(
            @Param("userId") long userId,
            @Param("targetTurnId") String targetTurnId,
            @Param("now") LocalDateTime now);

    int markFailed(
            @Param("userId") long userId,
            @Param("targetTurnId") String targetTurnId,
            @Param("maxAttempts") int maxAttempts,
            @Param("detail") String detail,
            @Param("now") LocalDateTime now);

    int cleanup(@Param("before") LocalDateTime before);
}
