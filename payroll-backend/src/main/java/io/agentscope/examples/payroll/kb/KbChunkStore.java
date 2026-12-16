package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbChunkMapper;
import io.agentscope.examples.payroll.db.mapper.KbChunkMapper.ChunkInsert;
import io.agentscope.examples.payroll.db.mapper.KbChunkMapper.ChunkRow;
import io.agentscope.examples.payroll.db.mapper.KbChunkMapper.ContentRow;
import io.agentscope.examples.payroll.db.mapper.KbChunkMapper.VectorRow;
import io.agentscope.examples.payroll.db.mapper.KbChunkMapper.VectorUpdate;
import io.agentscope.examples.payroll.kb.KbEnums.ChunkLevel;
import io.agentscope.examples.payroll.kb.KbModels.Chunk;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_chunk 的 MyBatis 存储；向量以 JSON 文本存放，便于与 ES 索引互为回退。 */
@Repository
public class KbChunkStore {

    private final KbChunkMapper mapper;

    public KbChunkStore(KbChunkMapper mapper) {
        this.mapper = mapper;
    }

    public List<Chunk> findByDocument(long documentId) {
        try {
            return mapper.findByDocument(documentId).stream()
                    .map(KbChunkStore::toChunk)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块失败：" + e.getMessage(), e);
        }
    }

    public List<Chunk> findActiveBySeries(long seriesId) {
        try {
            return mapper.findActiveBySeries(seriesId).stream()
                    .map(KbChunkStore::toChunk)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块失败：" + e.getMessage(), e);
        }
    }

    /** 检索候选：不读 vector 列，按上限截断；向量在需要评分时再批量回取。 */
    public List<Chunk> findActiveMetaBySeries(long seriesId, int limit) {
        int bounded = Math.max(1, limit);
        try {
            return mapper.findActiveMetaBySeries(seriesId, bounded).stream()
                    .map(KbChunkStore::toChunk)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块失败：" + e.getMessage(), e);
        }
    }

    /** 检索候选的纯元数据版本：不含正文与向量，命中后按需回表补正文。 */
    public List<Chunk> findActiveKeysBySeries(long seriesId, int limit) {
        int bounded = Math.max(1, limit);
        try {
            return mapper.findActiveKeysBySeries(seriesId, bounded).stream()
                    .map(KbChunkStore::toChunk)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块失败：" + e.getMessage(), e);
        }
    }

    /** 按命中 ID 批量回表正文；只给最终 topK 与其依赖的去重/合并步骤使用。 */
    public Map<Long, String> findContentByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        try {
            Map<Long, String> result = new HashMap<>();
            for (ContentRow row : mapper.findContentByIds(ids)) {
                result.put(row.chunkId(), row.content());
            }
            return result;
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块正文失败：" + e.getMessage(), e);
        }
    }

    /** 批量回取向量文本，键为 chunk_id；缺失的键表示该分块没有向量。 */
    public Map<Long, String> findVectorsByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        try {
            Map<Long, String> result = new HashMap<>();
            for (VectorRow row : mapper.findVectorsByIds(ids)) {
                result.put(row.chunkId(), row.vector());
            }
            return result;
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块向量失败：" + e.getMessage(), e);
        }
    }

    public List<Chunk> findByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        try {
            return mapper.findByIds(ids).stream().map(KbChunkStore::toChunk).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块失败：" + e.getMessage(), e);
        }
    }

    public Optional<Chunk> findById(long chunkId) {
        try {
            return Optional.ofNullable(mapper.findById(chunkId)).map(KbChunkStore::toChunk);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块失败：" + e.getMessage(), e);
        }
    }

    public List<Chunk> findChildren(long parentChunkId) {
        try {
            return mapper.findChildren(parentChunkId).stream()
                    .map(KbChunkStore::toChunk)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询分块失败：" + e.getMessage(), e);
        }
    }

    public long countByDocument(long documentId) {
        try {
            return mapper.countByDocument(documentId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计分块失败：" + e.getMessage(), e);
        }
    }

    public long countBySeries(long seriesId) {
        try {
            return mapper.countBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计分块失败：" + e.getMessage(), e);
        }
    }

    public List<Chunk> findActiveIndexableByDocument(long documentId) {
        try {
            return mapper.findActiveIndexableByDocument(documentId).stream()
                    .map(KbChunkStore::toChunk)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询有效分块失败：" + e.getMessage(), e);
        }
    }

    public long countActiveIndexableByDocument(long documentId) {
        try {
            return mapper.countActiveIndexableByDocument(documentId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计有效分块失败：" + e.getMessage(), e);
        }
    }

    /** 系列内每个文档的 ACTIVE 可检索分块数（SINGLE/CHILD），用于 ES 对账。 */
    public Map<Long, Long> countActiveIndexableByDocumentForSeries(long seriesId) {
        try {
            Map<Long, Long> result = new HashMap<>();
            for (KbChunkMapper.DocumentChunkCountRow row :
                    mapper.countActiveIndexableByDocumentForSeries(seriesId)) {
                result.put(row.documentId(), row.count());
            }
            return result;
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计有效分块失败：" + e.getMessage(), e);
        }
    }

    public void deleteByDocument(long documentId) {
        try {
            mapper.deleteByDocument(documentId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除分块失败：" + e.getMessage(), e);
        }
    }

    public void deleteBySeries(long seriesId) {
        try {
            mapper.deleteBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除分块失败：" + e.getMessage(), e);
        }
    }

    /** 批量回写向量，一条 CASE 语句完成一批更新。 */
    public void updateVectorsBatch(List<Long> chunkIds, List<String> vectors, String vectorSource) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        if (chunkIds.size() != vectors.size()) {
            throw new IllegalArgumentException("向量回写参数数量不一致");
        }
        List<VectorUpdate> rows = new ArrayList<>(chunkIds.size());
        for (int i = 0; i < chunkIds.size(); i++) {
            rows.add(new VectorUpdate(chunkIds.get(i), vectors.get(i)));
        }
        try {
            mapper.updateVectors(rows, vectorSource);
        } catch (DataAccessException e) {
            throw new IllegalStateException("批量更新分块向量失败：" + e.getMessage(), e);
        }
    }

    public void updateStatusByDocument(long documentId, String status) {
        try {
            mapper.updateStatusByDocument(documentId, status);
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新分块状态失败：" + e.getMessage(), e);
        }
    }

    /** 批量插入并返回自增主键，顺序与入参一致，供父子分块在同一事务外补齐引用。 */
    public List<Long> insertBatchReturningIds(List<Chunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        Instant now = Instant.now();
        List<ChunkInsert> rows = new ArrayList<>(chunks.size());
        for (Chunk chunk : chunks) {
            rows.add(toInsert(chunk, now));
        }
        try {
            mapper.insertBatch(rows);
        } catch (DataAccessException e) {
            throw new IllegalStateException("批量保存分块失败：" + e.getMessage(), e);
        }
        List<Long> ids = new ArrayList<>(rows.size());
        for (ChunkInsert row : rows) {
            if (row.getId() != null) {
                ids.add(row.getId());
            }
        }
        if (ids.size() != chunks.size()) {
            throw new IllegalStateException(
                    "批量保存分块返回的主键数量不一致：" + ids.size() + "/" + chunks.size());
        }
        return ids;
    }

    public long insert(Chunk chunk) {
        ChunkInsert row = toInsert(chunk, Instant.now());
        try {
            mapper.insert(row);
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存分块失败：" + e.getMessage(), e);
        }
        return row.getId();
    }

    private static ChunkInsert toInsert(Chunk chunk, Instant fallbackCreatedAt) {
        return new ChunkInsert(
                chunk.seriesId(),
                chunk.documentId(),
                chunk.parentChunkId(),
                chunk.level().name(),
                chunk.seq(),
                chunk.content(),
                chunk.contentHash(),
                chunk.tokenCount(),
                chunk.charStart(),
                chunk.charEnd(),
                chunk.pageNo(),
                chunk.bbox(),
                chunk.titlePath(),
                chunk.metadata(),
                chunk.vector(),
                chunk.vectorSource() == null ? "HASH" : chunk.vectorSource(),
                chunk.status() == null ? "ACTIVE" : chunk.status(),
                chunk.createdAt() == null ? fallbackCreatedAt : chunk.createdAt());
    }

    private static Chunk toChunk(ChunkRow row) {
        return new Chunk(
                row.chunkId(),
                row.seriesId(),
                row.documentId(),
                row.parentChunkId(),
                ChunkLevel.parse(row.chunkLevel(), ChunkLevel.SINGLE),
                row.seq(),
                row.content(),
                row.contentHash(),
                row.tokenCount(),
                row.charStart(),
                row.charEnd(),
                row.pageNo(),
                row.bbox(),
                row.titlePath(),
                row.metadata(),
                row.vector(),
                row.vectorSource(),
                row.status(),
                row.createdAt());
    }
}
