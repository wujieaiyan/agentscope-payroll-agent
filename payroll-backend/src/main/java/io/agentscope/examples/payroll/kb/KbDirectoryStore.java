package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbDirectoryMapper;
import io.agentscope.examples.payroll.db.mapper.KbDirectoryMapper.DirectoryInsert;
import io.agentscope.examples.payroll.db.mapper.KbDirectoryMapper.DirectoryRow;
import io.agentscope.examples.payroll.kb.KbModels.Directory;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_directory 的存储；目录路径以 /id/id/ 形式冗余存储便于前缀查询，SQL 在 {@link KbDirectoryMapper}。 */
@Repository
public class KbDirectoryStore {

    private final KbDirectoryMapper mapper;

    public KbDirectoryStore(KbDirectoryMapper mapper) {
        this.mapper = mapper;
    }

    public List<Directory> findBySeries(long seriesId) {
        try {
            return mapper.findBySeries(seriesId).stream().map(KbDirectoryStore::toDirectory).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询目录失败：" + e.getMessage(), e);
        }
    }

    public Optional<Directory> findById(long directoryId, long seriesId) {
        try {
            return Optional.ofNullable(mapper.findById(directoryId, seriesId))
                    .map(KbDirectoryStore::toDirectory);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询目录失败：" + e.getMessage(), e);
        }
    }

    public Optional<Directory> findRoot(long seriesId) {
        try {
            return Optional.ofNullable(mapper.findRoot(seriesId))
                    .map(KbDirectoryStore::toDirectory);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询目录失败：" + e.getMessage(), e);
        }
    }

    public List<Directory> findChildren(long seriesId, Long parentId) {
        try {
            return mapper.findChildren(seriesId, parentId).stream()
                    .map(KbDirectoryStore::toDirectory)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询目录失败：" + e.getMessage(), e);
        }
    }

    public List<Directory> findByPathPrefix(long seriesId, String pathPrefix) {
        try {
            return mapper.findByPathPrefix(seriesId, pathPrefix + "%").stream()
                    .map(KbDirectoryStore::toDirectory)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询目录失败：" + e.getMessage(), e);
        }
    }

    public boolean existsSibling(long seriesId, Long parentId, String name, Long excludeId) {
        try {
            return mapper.countSiblings(seriesId, parentId, name, excludeId) > 0;
        } catch (DataAccessException e) {
            throw new IllegalStateException("校验目录名称失败：" + e.getMessage(), e);
        }
    }

    public Directory insert(
            long seriesId,
            Long parentId,
            String name,
            String path,
            int depth,
            boolean root,
            int sortOrder,
            long createdBy) {
        Instant now = Instant.now();
        DirectoryInsert row =
                new DirectoryInsert(
                        seriesId,
                        parentId,
                        name,
                        path,
                        depth,
                        root,
                        sortOrder,
                        createdBy,
                        now,
                        now);
        try {
            mapper.insert(row);
            return findById(row.getDirectoryId(), seriesId).orElseThrow();
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建目录失败：" + e.getMessage(), e);
        }
    }

    public void rename(long directoryId, String name, int sortOrder) {
        try {
            mapper.rename(directoryId, name, sortOrder, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("重命名目录失败：" + e.getMessage(), e);
        }
    }

    public void move(long directoryId, Long parentId, String path, int depth, int sortOrder) {
        try {
            mapper.move(directoryId, parentId, path, depth, sortOrder, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("移动目录失败：" + e.getMessage(), e);
        }
    }

    public void updatePath(long directoryId, String path, int depth) {
        try {
            mapper.updatePath(directoryId, path, depth, Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新目录路径失败：" + e.getMessage(), e);
        }
    }

    public void delete(long directoryId) {
        try {
            mapper.delete(directoryId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除目录失败：" + e.getMessage(), e);
        }
    }

    public void deleteBySeries(long seriesId) {
        try {
            mapper.deleteBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理目录失败：" + e.getMessage(), e);
        }
    }

    private static Directory toDirectory(DirectoryRow row) {
        return new Directory(
                row.directoryId(),
                row.seriesId(),
                row.parentId(),
                row.name(),
                row.path(),
                row.depth(),
                row.root(),
                row.sortOrder(),
                row.createdBy(),
                row.createdAt(),
                row.updatedAt());
    }
}
