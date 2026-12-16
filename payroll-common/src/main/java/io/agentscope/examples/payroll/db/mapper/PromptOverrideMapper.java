package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 提示词覆盖：定义行持有 {@code current_version_id} 指针，版本行只追加。
 *
 * <p>写路径先 {@code SELECT ... FOR UPDATE} 锁定义行再分配版本号；左右连接列可能为 NULL，
 * 因此 {@code current_version_id} / {@code version_no} 用包装类型接收。
 */
public interface PromptOverrideMapper {

    record DefinitionRow(
            String promptKey,
            String baselinePath,
            String baselineHash,
            Long currentVersionId,
            Integer currentVersionNo,
            long revision,
            String createdBy,
            LocalDateTime createdAt,
            String updatedBy,
            LocalDateTime updatedAt) {}

    record VersionRow(
            int versionNo,
            long versionId,
            String bodyMd,
            String contentHash,
            int contentLength,
            String changeNote,
            String createdBy,
            LocalDateTime createdAt,
            boolean current) {}

    record LockRow(long revision, Long currentVersionId) {}

    record FingerprintRow(String promptKey, Long currentVersionId) {}

    /** 插入参数载体：record 不可变，自增主键 {@code versionId} 回填到这里。 */
    final class VersionInsert {

        private final String promptKey;
        private final int versionNo;
        private final String bodyMd;
        private final String contentHash;
        private final int contentLength;
        private final String changeNote;
        private final String createdBy;
        private Long versionId;

        public VersionInsert(
                String promptKey,
                int versionNo,
                String bodyMd,
                String contentHash,
                int contentLength,
                String changeNote,
                String createdBy) {
            this.promptKey = promptKey;
            this.versionNo = versionNo;
            this.bodyMd = bodyMd;
            this.contentHash = contentHash;
            this.contentLength = contentLength;
            this.changeNote = changeNote;
            this.createdBy = createdBy;
        }

        public String getPromptKey() {
            return promptKey;
        }

        public int getVersionNo() {
            return versionNo;
        }

        public String getBodyMd() {
            return bodyMd;
        }

        public String getContentHash() {
            return contentHash;
        }

        public int getContentLength() {
            return contentLength;
        }

        public String getChangeNote() {
            return changeNote;
        }

        public String getCreatedBy() {
            return createdBy;
        }

        public Long getVersionId() {
            return versionId;
        }

        public void setVersionId(Long versionId) {
            this.versionId = versionId;
        }

        public long versionId() {
            return versionId == null ? 0L : versionId;
        }
    }

    List<DefinitionRow> definitions();

    DefinitionRow definition(@Param("key") String key);

    List<VersionRow> versions(@Param("key") String key);

    String currentBody(@Param("key") String key);

    LockRow lock(@Param("key") String key);

    int insertDefinition(
            @Param("key") String key,
            @Param("baselinePath") String baselinePath,
            @Param("baselineHash") String baselineHash,
            @Param("actor") String actor);

    int nextVersionNo(@Param("key") String key);

    void insertVersion(VersionInsert row);

    Long versionId(@Param("key") String key, @Param("versionNo") int versionNo);

    int updatePointer(
            @Param("key") String key,
            @Param("versionId") long versionId,
            @Param("actor") String actor);

    int deleteVersions(@Param("key") String key);

    int deleteDefinition(@Param("key") String key);

    List<FingerprintRow> fingerprintRows();
}
