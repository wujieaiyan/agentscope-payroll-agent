package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * kb_directory 的语句边界；目录路径以 /id/id/ 形式冗余存储便于前缀查询。
 *
 * <p>{@code parent_id} 为空的分支由 XML 用 IS NULL 处理；{@code is_root} 直接以布尔列收发。
 */
public interface KbDirectoryMapper {

    record DirectoryRow(
            long directoryId,
            long seriesId,
            Long parentId,
            String name,
            String path,
            int depth,
            boolean root,
            int sortOrder,
            long createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    /** 目录 INSERT 的自增主键回填载体；{@code parentId} 为空时写 NULL。 */
    final class DirectoryInsert {

        private final long seriesId;
        private final Long parentId;
        private final String name;
        private final String path;
        private final int depth;
        private final boolean root;
        private final int sortOrder;
        private final long createdBy;
        private final Instant createdAt;
        private final Instant updatedAt;
        private long directoryId;

        public DirectoryInsert(
                long seriesId,
                Long parentId,
                String name,
                String path,
                int depth,
                boolean root,
                int sortOrder,
                long createdBy,
                Instant createdAt,
                Instant updatedAt) {
            this.seriesId = seriesId;
            this.parentId = parentId;
            this.name = name;
            this.path = path;
            this.depth = depth;
            this.root = root;
            this.sortOrder = sortOrder;
            this.createdBy = createdBy;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public Long getParentId() {
            return parentId;
        }

        public String getName() {
            return name;
        }

        public String getPath() {
            return path;
        }

        public int getDepth() {
            return depth;
        }

        public boolean isRoot() {
            return root;
        }

        public int getSortOrder() {
            return sortOrder;
        }

        public long getCreatedBy() {
            return createdBy;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public Instant getUpdatedAt() {
            return updatedAt;
        }

        public long getDirectoryId() {
            return directoryId;
        }

        public void setDirectoryId(long directoryId) {
            this.directoryId = directoryId;
        }
    }

    List<DirectoryRow> findBySeries(@Param("seriesId") long seriesId);

    DirectoryRow findById(
            @Param("directoryId") long directoryId, @Param("seriesId") long seriesId);

    DirectoryRow findRoot(@Param("seriesId") long seriesId);

    List<DirectoryRow> findChildren(
            @Param("seriesId") long seriesId, @Param("parentId") Long parentId);

    List<DirectoryRow> findByPathPrefix(
            @Param("seriesId") long seriesId, @Param("pattern") String pattern);

    int countSiblings(
            @Param("seriesId") long seriesId,
            @Param("parentId") Long parentId,
            @Param("name") String name,
            @Param("excludeId") Long excludeId);

    void insert(DirectoryInsert row);

    int rename(
            @Param("directoryId") long directoryId,
            @Param("name") String name,
            @Param("sortOrder") int sortOrder,
            @Param("updatedAt") Instant updatedAt);

    int move(
            @Param("directoryId") long directoryId,
            @Param("parentId") Long parentId,
            @Param("path") String path,
            @Param("depth") int depth,
            @Param("sortOrder") int sortOrder,
            @Param("updatedAt") Instant updatedAt);

    int updatePath(
            @Param("directoryId") long directoryId,
            @Param("path") String path,
            @Param("depth") int depth,
            @Param("updatedAt") Instant updatedAt);

    int delete(@Param("directoryId") long directoryId);

    int deleteBySeries(@Param("seriesId") long seriesId);
}
