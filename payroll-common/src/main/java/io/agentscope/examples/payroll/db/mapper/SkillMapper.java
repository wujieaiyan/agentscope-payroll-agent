package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 技能表（{@code skill_definition} / {@code skill_version} / {@code skill_resource} /
 * {@code skill_blob}）的语句集合。
 *
 * <p>统一 MySQL 方言，H2（{@code MODE=MySQL}）作为执行器：blob upsert 只保留
 * {@code ON DUPLICATE KEY UPDATE}，不再按引擎分叉。
 *
 * <p>版本号只在拥有定义行锁的事务里分配；本接口不表达事务，事务由
 * {@code skill.SkillWriteDao} 的 {@code @Transactional} 方法提供。
 */
public interface SkillMapper {

    record DefinitionRow(
            String skillId,
            String description,
            String tags,
            String skillVersion,
            boolean builtin,
            boolean executionEnabled,
            String contentHash,
            int contentLength,
            int resourceCount,
            String resourceHash,
            Long currentVersionId,
            long revision,
            LocalDateTime updatedAt) {}

    record SummaryRow(
            String skillId,
            String description,
            boolean builtin,
            int contentLength,
            int resourceCount,
            LocalDateTime updatedAt,
            String updatedBy,
            long revision,
            Long currentVersionId,
            Integer versionNo,
            String metaJson) {}

    record ProvenanceRow(String createdBy, LocalDateTime createdAt, String updatedBy) {}

    record SetupPathRow(String skillId, String path) {}

    record VersionAtRow(
            long versionId,
            int versionNo,
            String bodyMd,
            int contentLength,
            String changeNote,
            String createdBy,
            LocalDateTime createdAt) {}

    record VersionBodyRow(int versionNo, String bodyMd) {}

    record VersionTargetRow(long versionId, String bodyMd, String contentHash) {}

    record VersionTextRow(long versionId, String bodyMd, String metaJson) {}

    record TimelineRow(
            long versionId,
            int versionNo,
            String changeNote,
            int contentLength,
            String createdBy,
            LocalDateTime createdAt) {}

    record ResourceRow(
            String path, String sha256, long sizeBytes, String mediaType, boolean binary) {}

    record VersionResourceRow(
            long versionId,
            String path,
            String sha256,
            long sizeBytes,
            String mediaType,
            boolean binary) {}

    record AggregateRevisionRow(String skillId, long revision, LocalDateTime updatedAt) {}

    record PublishViewRow(
            long requestId,
            String skillId,
            long targetVersionId,
            Integer targetVersionNo,
            String contentHash,
            String targetDescription,
            boolean targetExecutionEnabled,
            String state,
            String changeNote,
            String submittedBy,
            LocalDateTime submittedAt,
            String reviewedBy,
            LocalDateTime reviewedAt,
            String reviewNote,
            String revision,
            Integer currentVersionNo) {}

    record LockedPublishRow(
            long requestId,
            String skillId,
            long targetVersionId,
            String contentHash,
            String targetDescription,
            boolean targetExecutionEnabled,
            String submittedBy) {}

    /** 插入参数载体：record 不可变，自增主键 {@code versionId} 回填到这里。 */
    final class VersionInsert {

        private final String skillId;
        private final int versionNo;
        private final String bodyMd;
        private final String metaJson;
        private final String contentHash;
        private final int contentLength;
        private final String changeNote;
        private final String createdBy;
        private Long versionId;

        public VersionInsert(
                String skillId,
                int versionNo,
                String bodyMd,
                String metaJson,
                String contentHash,
                int contentLength,
                String changeNote,
                String createdBy) {
            this.skillId = skillId;
            this.versionNo = versionNo;
            this.bodyMd = bodyMd;
            this.metaJson = metaJson;
            this.contentHash = contentHash;
            this.contentLength = contentLength;
            this.changeNote = changeNote;
            this.createdBy = createdBy;
        }

        public String getSkillId() {
            return skillId;
        }

        public int getVersionNo() {
            return versionNo;
        }

        public String getBodyMd() {
            return bodyMd;
        }

        public String getMetaJson() {
            return metaJson;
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

    List<DefinitionRow> selectCatalog();

    DefinitionRow selectDefinition(@Param("skillId") String skillId);

    DefinitionRow lockDefinition(@Param("skillId") String skillId);

    List<SummaryRow> selectSummaries();

    List<SetupPathRow> selectSetupPaths(
            @Param("skillIds") List<String> skillIds, @Param("setupPath") String setupPath);

    ProvenanceRow selectProvenance(@Param("skillId") String skillId);

    VersionAtRow selectVersionAt(
            @Param("skillId") String skillId, @Param("versionNo") int versionNo);

    VersionBodyRow selectVersionBody(@Param("versionId") long versionId);

    String selectMetaJson(@Param("versionId") long versionId);

    List<TimelineRow> selectVersionTimeline(@Param("skillId") String skillId);

    VersionTargetRow selectVersionByNo(
            @Param("skillId") String skillId, @Param("versionNo") int versionNo);

    Integer selectMaxVersionNo(@Param("skillId") String skillId);

    int selectNextSortOrder();

    List<AggregateRevisionRow> selectAggregateRevision();

    List<ResourceRow> selectResources(@Param("versionId") long versionId);

    List<VersionTextRow> selectVersionsByIds(@Param("versionIds") List<Long> versionIds);

    List<VersionResourceRow> selectResourcesByIds(@Param("versionIds") List<Long> versionIds);

    long countResourceReferences(@Param("sha256") String sha256);

    void insertVersion(VersionInsert row);

    int updateVersionMeta(
            @Param("metaJson") String metaJson, @Param("versionId") long versionId);

    int updateVersionNote(
            @Param("changeNote") String changeNote, @Param("versionId") long versionId);

    int insertResource(
            @Param("versionId") long versionId,
            @Param("skillId") String skillId,
            @Param("path") String path,
            @Param("sha256") String sha256,
            @Param("sizeBytes") long sizeBytes,
            @Param("mediaType") String mediaType);

    int copyResources(
            @Param("toVersionId") long toVersionId, @Param("fromVersionId") long fromVersionId);

    int deleteResourcesOfVersion(@Param("versionId") long versionId);

    int deleteResourceRow(
            @Param("versionId") long versionId, @Param("path") String path);

    int deleteResourcesOfSkill(@Param("skillId") String skillId);

    int deleteVersionsOfSkill(@Param("skillId") String skillId);

    int deleteDefinition(@Param("skillId") String skillId);

    int insertDefinition(
            @Param("skillId") String skillId,
            @Param("name") String name,
            @Param("description") String description,
            @Param("tags") String tags,
            @Param("skillVersion") String skillVersion,
            @Param("executionEnabled") boolean executionEnabled,
            @Param("contentHash") String contentHash,
            @Param("contentLength") int contentLength,
            @Param("resourceCount") int resourceCount,
            @Param("resourceBytes") long resourceBytes,
            @Param("resourceHash") String resourceHash,
            @Param("currentVersionId") long currentVersionId,
            @Param("revision") long revision,
            @Param("createdBy") String createdBy,
            @Param("updatedBy") String updatedBy,
            @Param("builtin") boolean builtin,
            @Param("sortOrder") int sortOrder);

    int updateDefinition(
            @Param("skillId") String skillId,
            @Param("description") String description,
            @Param("tags") String tags,
            @Param("skillVersion") String skillVersion,
            @Param("executionEnabled") boolean executionEnabled,
            @Param("contentHash") String contentHash,
            @Param("contentLength") int contentLength,
            @Param("resourceCount") int resourceCount,
            @Param("resourceBytes") long resourceBytes,
            @Param("resourceHash") String resourceHash,
            @Param("currentVersionId") long currentVersionId,
            @Param("revision") long revision,
            @Param("updatedBy") String updatedBy);

    List<PublishViewRow> selectPendingRequests();

    PublishViewRow selectPendingRequestOfSkill(@Param("skillId") String skillId);

    PublishViewRow selectPublishRequestById(@Param("requestId") long requestId);

    int updatePublishRequest(
            @Param("targetVersionId") long targetVersionId,
            @Param("contentHash") String contentHash,
            @Param("targetDescription") String targetDescription,
            @Param("targetExecutionEnabled") boolean targetExecutionEnabled,
            @Param("changeNote") String changeNote,
            @Param("submittedBy") String submittedBy,
            @Param("revision") String revision,
            @Param("skillId") String skillId);

    int insertPublishRequest(
            @Param("skillId") String skillId,
            @Param("targetVersionId") long targetVersionId,
            @Param("contentHash") String contentHash,
            @Param("targetDescription") String targetDescription,
            @Param("targetExecutionEnabled") boolean targetExecutionEnabled,
            @Param("changeNote") String changeNote,
            @Param("submittedBy") String submittedBy,
            @Param("revision") String revision);

    LockedPublishRow lockPublishRequest(@Param("requestId") long requestId);

    int markPublishReviewed(
            @Param("state") String state,
            @Param("reviewedBy") String reviewedBy,
            @Param("reviewNote") String reviewNote,
            @Param("requestId") long requestId);

    long countPendingRequests();

    int upsertBlob(
            @Param("sha256") String sha256,
            @Param("storageKey") String storageKey,
            @Param("sizeBytes") long sizeBytes,
            @Param("mediaType") String mediaType,
            @Param("storageLocation") String storageLocation);
}
