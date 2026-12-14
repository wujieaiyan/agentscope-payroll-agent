package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code kb_tag} 与 {@code kb_document_tag} 的语句边界。
 *
 * <p>行记录只承载原始列；排序（{@code ORDER BY name}）与按文档分组的聚合留在 SQL 与
 * {@code KbTagStore}，Mapper 不感知 {@code KbModels.Tag}。
 */
public interface KbTagMapper {

    record TagRow(
            long tagId,
            long seriesId,
            String name,
            String color,
            long createdBy,
            Instant createdAt) {}

    /** JOIN 行：标签列 + 关联表上的 {@code document_id}，用于按文档分组。 */
    record TagDocumentRow(
            long documentId,
            long tagId,
            long seriesId,
            String name,
            String color,
            long createdBy,
            Instant createdAt) {}

    record TagCountRow(long tagId, int total) {}

    /** 插入参数载体：自增主键 {@code tagId} 回填到这里。 */
    final class TagInsert {

        private final long seriesId;
        private final String name;
        private final String color;
        private final long createdBy;
        private final Instant createdAt;
        private long tagId;

        public TagInsert(long seriesId, String name, String color, long createdBy, Instant createdAt) {
            this.seriesId = seriesId;
            this.name = name;
            this.color = color;
            this.createdBy = createdBy;
            this.createdAt = createdAt;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public String getName() {
            return name;
        }

        public String getColor() {
            return color;
        }

        public long getCreatedBy() {
            return createdBy;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public long getTagId() {
            return tagId;
        }

        public void setTagId(long tagId) {
            this.tagId = tagId;
        }
    }

    /** 批量关联插入载体：文档与标签的绑定行，无自增键对外暴露。 */
    final class TagLinkInsert {

        private final long documentId;
        private final long tagId;
        private final long seriesId;

        public TagLinkInsert(long documentId, long tagId, long seriesId) {
            this.documentId = documentId;
            this.tagId = tagId;
            this.seriesId = seriesId;
        }

        public long getDocumentId() {
            return documentId;
        }

        public long getTagId() {
            return tagId;
        }

        public long getSeriesId() {
            return seriesId;
        }
    }

    List<TagRow> findBySeries(@Param("seriesId") long seriesId);

    TagRow findById(@Param("tagId") long tagId, @Param("seriesId") long seriesId);

    TagRow findByName(@Param("seriesId") long seriesId, @Param("name") String name);

    void insert(TagInsert row);

    int update(
            @Param("tagId") long tagId, @Param("name") String name, @Param("color") String color);

    int deleteDocumentTagsByTag(@Param("tagId") long tagId);

    int deleteTag(@Param("tagId") long tagId);

    int deleteDocumentTags(@Param("documentId") long documentId);

    int insertDocumentTags(List<TagLinkInsert> links);

    int deleteDocumentTagsBySeries(@Param("seriesId") long seriesId);

    int deleteTagsBySeries(@Param("seriesId") long seriesId);

    List<TagDocumentRow> findByDocuments(@Param("ids") Collection<Long> documentIds);

    List<TagCountRow> countDocumentsByTag(@Param("seriesId") long seriesId);
}
