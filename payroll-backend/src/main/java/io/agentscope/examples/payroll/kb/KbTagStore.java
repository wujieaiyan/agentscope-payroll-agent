package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbTagMapper;
import io.agentscope.examples.payroll.db.mapper.KbTagMapper.TagCountRow;
import io.agentscope.examples.payroll.db.mapper.KbTagMapper.TagDocumentRow;
import io.agentscope.examples.payroll.db.mapper.KbTagMapper.TagInsert;
import io.agentscope.examples.payroll.db.mapper.KbTagMapper.TagLinkInsert;
import io.agentscope.examples.payroll.db.mapper.KbTagMapper.TagRow;
import io.agentscope.examples.payroll.kb.KbModels.Tag;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_tag 与 kb_document_tag 的 Mapper 存储。 */
@Repository
public class KbTagStore {

    private final KbTagMapper mapper;

    public KbTagStore(KbTagMapper mapper) {
        this.mapper = mapper;
    }

    public List<Tag> findBySeries(long seriesId) {
        try {
            return mapper.findBySeries(seriesId).stream().map(KbTagStore::toTag).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询标签失败：" + e.getMessage(), e);
        }
    }

    public Optional<Tag> findById(long tagId, long seriesId) {
        try {
            return Optional.ofNullable(mapper.findById(tagId, seriesId)).map(KbTagStore::toTag);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询标签失败：" + e.getMessage(), e);
        }
    }

    public Optional<Tag> findByName(long seriesId, String name) {
        try {
            return Optional.ofNullable(mapper.findByName(seriesId, name)).map(KbTagStore::toTag);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询标签失败：" + e.getMessage(), e);
        }
    }

    public Tag insert(long seriesId, String name, String color, long createdBy) {
        TagInsert draft = new TagInsert(seriesId, name, color, createdBy, Instant.now());
        try {
            mapper.insert(draft);
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建标签失败：" + e.getMessage(), e);
        }
        return findById(draft.getTagId(), seriesId).orElseThrow();
    }

    public void update(long tagId, String name, String color) {
        try {
            mapper.update(tagId, name, color);
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新标签失败：" + e.getMessage(), e);
        }
    }

    public void delete(long tagId) {
        try {
            mapper.deleteDocumentTagsByTag(tagId);
            mapper.deleteTag(tagId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除标签失败：" + e.getMessage(), e);
        }
    }

    public void replaceDocumentTags(long seriesId, long documentId, List<Long> tagIds) {
        try {
            mapper.deleteDocumentTags(documentId);
            if (tagIds == null || tagIds.isEmpty()) {
                return;
            }
            List<TagLinkInsert> links = new ArrayList<>(tagIds.size());
            for (Long tagId : tagIds) {
                links.add(new TagLinkInsert(documentId, tagId, seriesId));
            }
            mapper.insertDocumentTags(links);
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存文档标签失败：" + e.getMessage(), e);
        }
    }

    public void deleteDocumentTags(long documentId) {
        try {
            mapper.deleteDocumentTags(documentId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理文档标签失败：" + e.getMessage(), e);
        }
    }

    public void deleteSeriesTags(long seriesId) {
        try {
            mapper.deleteDocumentTagsBySeries(seriesId);
            mapper.deleteTagsBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理知识库标签失败：" + e.getMessage(), e);
        }
    }

    public Map<Long, List<Tag>> findByDocuments(Collection<Long> documentIds) {
        Map<Long, List<Tag>> result = new LinkedHashMap<>();
        if (documentIds == null || documentIds.isEmpty()) {
            return result;
        }
        try {
            for (TagDocumentRow row : mapper.findByDocuments(documentIds)) {
                result.computeIfAbsent(row.documentId(), key -> new ArrayList<>()).add(toTag(row));
            }
            return result;
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询文档标签失败：" + e.getMessage(), e);
        }
    }

    public Map<Long, Integer> countDocumentsByTag(long seriesId) {
        Map<Long, Integer> result = new LinkedHashMap<>();
        try {
            for (TagCountRow row : mapper.countDocumentsByTag(seriesId)) {
                result.put(row.tagId(), row.total());
            }
            return result;
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计标签失败：" + e.getMessage(), e);
        }
    }

    private static Tag toTag(TagRow row) {
        return new Tag(
                row.tagId(), row.seriesId(), row.name(), row.color(), row.createdBy(), row.createdAt());
    }

    private static Tag toTag(TagDocumentRow row) {
        return new Tag(
                row.tagId(), row.seriesId(), row.name(), row.color(), row.createdBy(), row.createdAt());
    }
}
