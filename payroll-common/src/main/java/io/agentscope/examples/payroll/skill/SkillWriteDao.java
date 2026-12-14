package io.agentscope.examples.payroll.skill;

import io.agentscope.examples.payroll.db.mapper.SkillMapper;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.DefinitionRow;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.LockedPublishRow;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.PublishViewRow;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.ResourceRow;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.VersionBodyRow;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.VersionInsert;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.VersionTargetRow;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 技能写路径的独立事务组件（规格 §5.5）：{@link JdbcSkillStore} 的公开入口只在事务外准备
 * blob 字节，真正的多语句同成同败都发生在这里。
 *
 * <p>拆成独立类有两个理由：{@code @Transactional} 必须落在可被代理的公开方法上，而不能是 store
 * 的私有方法；blob 介质 IO 也不能出现在事务体里，否则回滚清理与数据库连接会互相拖住。
 *
 * <p>版本号只在持有 {@code skill_definition} 行锁后分配，{@code revision} 乐观并发与 SQLState 23 的
 * 唯一键冲突按原语义映射：冲突报 409，介质写坏报 503。
 */
public class SkillWriteDao {

    private static final String EMPTY_META_JSON = "{}";

    private static final int MAX_TAGS_CHARS = 512;

    private static final int MAX_VERSION_CHARS = 32;

    private static final int MAX_CHANGE_NOTE_CHARS = 200;

    /**
     * 已拆成列的 frontmatter 键不再重复进 {@code meta_json}：同一份数据只能有一处真相，
     * 否则改了列、元信息视图仍回显旧值。
     */
    private static final Set<String> COLUMNAR_META_KEYS =
            Set.of(
                    "name",
                    "description",
                    "tags",
                    "version",
                    "execution",
                    SkillExecutions.META_ENABLED);

    private final SkillMapper mapper;

    public SkillWriteDao(SkillMapper mapper) {
        this.mapper = mapper;
    }

    /** 字节已在事务外落盘的清单行；事务里只写指针，不再碰介质。 */
    public record BlobWrite(
            String path, String sha256, String storageKey, long sizeBytes, String mediaType) {}

    /**
     * 保存正文（可选同时替换文件包）。
     *
     * @param metadata 导入项目的 frontmatter；{@code null} 表示沿用当前行的元信息
     * @param replaceResources 为真时用 {@code blobs} 整包替换当前版本清单
     * @param createIfMissing {@code false} 时行已被并发删除会报「技能不存在」，而不是补插一条
     */
    public record WriteCommand(
            String skillId,
            String description,
            String body,
            String contentHash,
            boolean executionEnabled,
            Map<String, Object> metadata,
            boolean replaceResources,
            List<BlobWrite> blobs,
            String changeNote,
            String expectedRevision,
            boolean createIfMissing,
            String operator,
            String blobLocation) {}

    public record FilesCommand(
            String skillId,
            String expectedRevision,
            String operator,
            List<BlobWrite> blobs,
            String blobLocation) {}

    public record WriteFileCommand(
            String skillId,
            String path,
            BlobWrite blob,
            String expectedRevision,
            String operator,
            String blobLocation) {}

    public record DeleteFileCommand(
            String skillId, String path, String expectedRevision, String operator) {}

    public record DeleteCommand(String skillId, String expectedRevision) {}

    /** 回滚前按目标清单验字节：事务里只有清单，介质存在性由调用方回调提供。 */
    public record RollbackCommand(
            String skillId,
            int versionNo,
            String expectedRevision,
            String operator,
            BlobPresence presence) {}

    public record StageCommand(
            String skillId,
            String targetDescription,
            String body,
            String contentHash,
            boolean executionEnabled,
            String expectedRevision,
            String changeNote,
            String submitter) {}

    public record ApproveCommand(
            long requestId, String expectedRevision, String actor, BlobPresence presence) {}

    public record RejectCommand(long requestId, String actor, String reviewNote) {}

    public record WithdrawCommand(long requestId, String actor) {}

    public record PublishOutcome(SkillPublishRequest request, long pendingCount) {}

    public record WriteResult(
            String skillId,
            String description,
            List<String> tags,
            String version,
            boolean builtin,
            boolean executionEnabled,
            String contentHash,
            int contentLength,
            int resourceCount,
            String resourceHash,
            List<ResourceRow> resources,
            long versionId,
            long revision) {

        static WriteResult of(String skillId, Pending pending) {
            Meta meta = pending.meta();
            return new WriteResult(
                    skillId,
                    meta.description(),
                    meta.tags(),
                    meta.version(),
                    pending.builtin(),
                    meta.executionEnabled(),
                    pending.contentHash(),
                    pending.contentLength(),
                    pending.resources().size(),
                    resourceHashOf(pending.resources()),
                    List.copyOf(pending.resources()),
                    pending.versionId(),
                    pending.revision());
        }
    }

    @FunctionalInterface
    public interface BlobPresence {
        boolean present(String sha256);
    }

    /** 一次写入要落进定义行与版本行的元信息（已清洗，列宽在绑定前校验）。 */
    private record Meta(
            String description,
            List<String> tags,
            String version,
            boolean executionEnabled,
            String metaJson) {}

    /**
     * 一次写入算完资源清单后定义行应有的样子。三个 {@code resource_*} 由清单现算——规格 §8
     * 步骤 4 要求它们与步骤 3 写入的行同事务重算，否则指纹会漂。
     */
    private record Pending(
            Meta meta,
            boolean builtin,
            String contentHash,
            int contentLength,
            long versionId,
            List<ResourceRow> resources,
            long revision,
            String operator) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult write(WriteCommand command) {
        String skillId = command.skillId();
        try {
            DefinitionRow locked = mapper.lockDefinition(skillId);
            if (locked == null && !command.createIfMissing()) {
                throw new PayrollException("技能不存在：" + skillId);
            }
            requireRevision(locked == null ? null : locked.revision(), command.expectedRevision());
            Meta meta =
                    metaOf(
                            locked,
                            command.metadata(),
                            command.description(),
                            command.executionEnabled());
            List<BlobWrite> incoming = command.replaceResources() ? command.blobs() : List.of();
            Pending pending =
                    locked == null
                            ? insertSkill(
                                    skillId,
                                    meta,
                                    command.body(),
                                    command.contentHash(),
                                    incoming,
                                    command.changeNote(),
                                    command.operator(),
                                    command.blobLocation())
                            : updateSkill(
                                    skillId,
                                    locked,
                                    meta,
                                    command.body(),
                                    command.contentHash(),
                                    incoming,
                                    command.replaceResources(),
                                    command.changeNote(),
                                    command.operator(),
                                    command.blobLocation());
            return WriteResult.of(skillId, pending);
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + skillId);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + skillId + " 失败", e);
        }
    }

    /** 全量替换文件包：不追加正文版本（版本只跟正文走），当前版本清单原地重建并重算指纹。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ResourceRow> replaceFiles(FilesCommand command) {
        String skillId = command.skillId();
        try {
            DefinitionRow locked =
                    lockRow(skillId, command.expectedRevision(), "技能不存在：" + skillId);
            long versionId = versionIdOf(locked);
            List<ResourceRow> resources =
                    rebuildResources(
                            versionId, skillId, command.blobs(), command.blobLocation());
            return replaceResources(locked, resources, command.operator()).resources();
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + skillId);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + skillId + " 失败", e);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteFile(DeleteFileCommand command) {
        String skillId = command.skillId();
        try {
            DefinitionRow locked =
                    lockRow(
                            skillId,
                            command.expectedRevision(),
                            "技能不存在或未落库：" + skillId);
            long versionId = versionIdOf(locked);
            if (mapper.deleteResourceRow(versionId, command.path()) == 0) {
                throw new PayrollException("文件不存在：" + command.path());
            }
            replaceResources(locked, normalize(mapper.selectResources(versionId)), command.operator());
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + skillId);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + skillId + " 失败", e);
        }
    }

    /**
     * 单文件写：只 upsert 目标路径那一行清单，其余文件不读不写，因此耗时不随文件数增长。
     * 先删同路径旧行再插入，等价于覆盖；新文件的删除命中 0 行，不影响结果。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ResourceRow> writeFile(WriteFileCommand command) {
        String skillId = command.skillId();
        try {
            DefinitionRow locked =
                    lockRow(
                            skillId,
                            command.expectedRevision(),
                            "技能不存在或未落库：" + skillId);
            long versionId = versionIdOf(locked);
            mapper.deleteResourceRow(versionId, command.path());
            writeResources(versionId, skillId, List.of(command.blob()), command.blobLocation());
            return replaceResources(
                            locked, normalize(mapper.selectResources(versionId)), command.operator())
                    .resources();
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + skillId);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + skillId + " 失败", e);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(DeleteCommand command) {
        String skillId = command.skillId();
        try {
            lockRow(
                    skillId,
                    command.expectedRevision(),
                    RoleSkills.ids().contains(skillId)
                            ? "内置技能没有落库版本，不能删除"
                            : "技能不存在：" + skillId);
            // 只删清单与版本行：字节可能与其他技能共享，回收归保留期巡检。
            mapper.deleteResourcesOfSkill(skillId);
            mapper.deleteVersionsOfSkill(skillId);
            mapper.deleteDefinition(skillId);
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + skillId);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + skillId + " 失败", e);
        }
    }

    /**
     * 回滚：追加一条正文与清单都复用目标版本的新版本行，再把 {@code current_version_id} 移过去，
     * 历史行一字不改。{@code meta_json} 沿用当前版本而不是目标版本。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult rollback(RollbackCommand command) {
        String skillId = command.skillId();
        try {
            DefinitionRow locked =
                    lockRow(
                            skillId,
                            command.expectedRevision(),
                            "技能不存在或未落库：" + skillId);
            VersionBodyRow current =
                    requireVersionBody(versionIdOf(locked), "技能正文缺失：" + skillId);
            if (current.versionNo() == command.versionNo()) {
                throw new PayrollException("v" + command.versionNo() + " 已是当前版本，无需回滚");
            }
            VersionTargetRow target = mapper.selectVersionByNo(skillId, command.versionNo());
            if (target == null) {
                throw new PayrollException("技能 " + skillId + " 没有 v" + command.versionNo() + " 版本");
            }
            List<ResourceRow> targetResources = normalize(mapper.selectResources(target.versionId()));
            // 先按目标清单验字节，再动库：验不过就整笔事务不提交，不会留下空版本行。
            requireBlobsPresent(
                    skillId, command.versionNo(), targetResources, command.presence());
            String writer = operatorOrNull(command.operator());
            long versionId =
                    insertVersion(
                            skillId,
                            nextVersionNo(skillId),
                            target.bodyMd(),
                            target.contentHash(),
                            selectMetaJson(versionIdOf(locked)),
                            "回滚自 v" + command.versionNo(),
                            writer);
            List<ResourceRow> resources = copyResources(target.versionId(), versionId);
            Meta meta = metaOf(locked, null, text(locked.description()), locked.executionEnabled());
            Pending pending =
                    rewriteDefinition(
                            locked,
                            meta,
                            target.contentHash(),
                            target.bodyMd().length(),
                            versionId,
                            resources,
                            writer);
            return WriteResult.of(skillId, pending);
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + skillId);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + skillId + " 失败", e);
        }
    }

    /**
     * 暂存发布：正文追加新版本行、清单复用当前版本，但<b>不动</b> {@code current_version_id}
     * 与定义行 {@code revision}——运行期只认指针，所以审批前线上看不到新正文。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PublishOutcome stagePublish(StageCommand command) {
        String skillId = command.skillId();
        try {
            DefinitionRow locked =
                    lockRow(
                            skillId,
                            command.expectedRevision(),
                            "技能不存在或未落库：" + skillId);
            boolean bodyChanged = !command.contentHash().equals(text(locked.contentHash()));
            if (!bodyChanged
                    && command.targetDescription().equals(text(locked.description()))
                    && command.executionEnabled() == locked.executionEnabled()) {
                throw new PayrollException("内容与当前版本一致，没有可提交的变更");
            }
            long currentVersionId = versionIdOf(locked);
            long targetVersionId =
                    bodyChanged
                            ? insertVersion(
                                    skillId,
                                    nextVersionNo(skillId),
                                    command.body(),
                                    command.contentHash(),
                                    selectMetaJson(currentVersionId),
                                    command.changeNote(),
                                    command.submitter())
                            : currentVersionId;
            if (bodyChanged) {
                copyResources(currentVersionId, targetVersionId);
            }
            int updated =
                    mapper.updatePublishRequest(
                            targetVersionId,
                            command.contentHash(),
                            command.targetDescription(),
                            command.executionEnabled(),
                            command.changeNote(),
                            command.submitter(),
                            String.valueOf(locked.revision()),
                            skillId);
            if (updated == 0) {
                mapper.insertPublishRequest(
                        skillId,
                        targetVersionId,
                        command.contentHash(),
                        command.targetDescription(),
                        command.executionEnabled(),
                        command.changeNote(),
                        command.submitter(),
                        String.valueOf(locked.revision()));
            }
            PublishViewRow staged = mapper.selectPendingRequestOfSkill(skillId);
            if (staged == null) {
                throw new PayrollException("发布请求写入后未能读回：" + skillId);
            }
            return new PublishOutcome(toRequest(staged), mapper.countPendingRequests());
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + skillId);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + skillId + " 失败", e);
        }
    }

    /**
     * 审批通过：同事务内置 {@code APPROVED} → 前移指针 → {@code revision + 1} → 释放待审名额。
     * 先无锁读请求拿 skill_id，再按「定义行 → 请求行」加锁，与 stagePublish 同序，避免 MySQL 死锁。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PublishOutcome approvePublish(ApproveCommand command) {
        String subject = "发布请求#" + command.requestId();
        try {
            PublishViewRow preview = mapper.selectPublishRequestById(command.requestId());
            if (preview == null) {
                throw new PayrollNotFoundException(
                        "待审发布请求不存在或已处理：" + command.requestId());
            }
            DefinitionRow locked =
                    lockRow(
                            preview.skillId(),
                            command.expectedRevision(),
                            "技能不存在：" + preview.skillId());
            LockedPublishRow pending = lockPublish(command.requestId());
            if (text(pending.submittedBy()).equals(command.actor())) {
                throw new PayrollForbiddenException("不能审批自己提交的发布请求");
            }
            VersionBodyRow target =
                    requireVersionBody(
                            pending.targetVersionId(),
                            "发布目标版本不存在：" + pending.targetVersionId());
            List<ResourceRow> resources = normalize(mapper.selectResources(pending.targetVersionId()));
            requireBlobsPresent(
                    pending.skillId(), target.versionNo(), resources, command.presence());
            rewriteDefinition(
                    locked,
                    metaOf(
                            locked,
                            null,
                            text(pending.targetDescription()),
                            pending.targetExecutionEnabled()),
                    text(pending.contentHash()),
                    target.bodyMd().length(),
                    pending.targetVersionId(),
                    resources,
                    command.actor());
            markReviewed(
                    command.requestId(), SkillPublishRequest.APPROVED, command.actor(), "");
            PublishViewRow approved = mapper.selectPublishRequestById(command.requestId());
            return new PublishOutcome(toRequest(approved), mapper.countPendingRequests());
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + subject);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + subject + " 失败", e);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PublishOutcome rejectPublish(RejectCommand command) {
        String subject = "发布请求#" + command.requestId();
        try {
            LockedPublishRow pending = lockPublish(command.requestId());
            if (text(pending.submittedBy()).equals(command.actor())) {
                throw new PayrollForbiddenException("不能复核自己提交的发布请求");
            }
            markReviewed(
                    command.requestId(),
                    SkillPublishRequest.REJECTED,
                    command.actor(),
                    command.reviewNote());
            PublishViewRow rejected = mapper.selectPublishRequestById(command.requestId());
            return new PublishOutcome(toRequest(rejected), mapper.countPendingRequests());
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + subject);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + subject + " 失败", e);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PublishOutcome withdrawPublish(WithdrawCommand command) {
        String subject = "发布请求#" + command.requestId();
        try {
            LockedPublishRow pending = lockPublish(command.requestId());
            if (!text(pending.submittedBy()).equals(command.actor())) {
                throw new PayrollForbiddenException("只能撤回自己提交的发布请求");
            }
            markReviewed(
                    command.requestId(), SkillPublishRequest.WITHDRAWN, command.actor(), "");
            PublishViewRow withdrawn = mapper.selectPublishRequestById(command.requestId());
            return new PublishOutcome(toRequest(withdrawn), mapper.countPendingRequests());
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("技能已存在：" + subject);
        } catch (DataAccessException e) {
            throw unavailable("写入技能 " + subject + " 失败", e);
        }
    }

    private Pending insertSkill(
            String skillId,
            Meta meta,
            String body,
            String contentHash,
            List<BlobWrite> blobs,
            String changeNote,
            String operator,
            String blobLocation) {
        boolean builtin = RoleSkills.ids().contains(skillId);
        String writer = operatorOrNull(operator);
        long versionId =
                insertVersion(
                        skillId,
                        1,
                        body,
                        contentHash,
                        meta.metaJson() == null ? EMPTY_META_JSON : meta.metaJson(),
                        changeNote,
                        writer);
        List<ResourceRow> resources = writeResources(versionId, skillId, blobs, blobLocation);
        Pending pending =
                new Pending(meta, builtin, contentHash, body.length(), versionId, resources, 1L, writer);
        mapper.insertDefinition(
                skillId,
                skillId,
                meta.description(),
                joinTags(meta.tags()),
                meta.version(),
                meta.executionEnabled(),
                pending.contentHash(),
                pending.contentLength(),
                pending.resources().size(),
                sumBytes(pending.resources()),
                resourceHashOf(pending.resources()),
                versionId,
                pending.revision(),
                writer,
                writer,
                builtin,
                mapper.selectNextSortOrder());
        return pending;
    }

    private Pending updateSkill(
            String skillId,
            DefinitionRow current,
            Meta meta,
            String body,
            String contentHash,
            List<BlobWrite> blobs,
            boolean replaceResources,
            String changeNote,
            String operator,
            String blobLocation) {
        String writer = operatorOrNull(operator);
        boolean bodyChanged = !contentHash.equals(text(current.contentHash()));
        String note = requireChangeNote(changeNote);
        long currentVersionId = versionIdOf(current);
        long versionId;
        List<ResourceRow> resources;
        if (bodyChanged) {
            // version_no 必须在行锁之后分配，否则并发写会撞 uk_skill_version_no（§8 步骤 1）。
            versionId =
                    insertVersion(
                            skillId,
                            nextVersionNo(skillId),
                            body,
                            contentHash,
                            meta.metaJson() == null
                                    ? selectMetaJson(currentVersionId)
                                    : meta.metaJson(),
                            note,
                            writer);
            resources =
                    replaceResources
                            ? writeResources(versionId, skillId, blobs, blobLocation)
                            : copyResources(currentVersionId, versionId);
        } else {
            versionId = currentVersionId;
            if (meta.metaJson() != null) {
                mapper.updateVersionMeta(meta.metaJson(), versionId);
            }
            // 正文没变就不追加版本行，说明改挂在当前版本上；空串视为「没填」，不清掉已有说明。
            if (!note.isEmpty()) {
                mapper.updateVersionNote(note, versionId);
            }
            resources =
                    replaceResources
                            ? rebuildResources(versionId, skillId, blobs, blobLocation)
                            : normalize(mapper.selectResources(versionId));
        }
        return rewriteDefinition(
                current, meta, contentHash, body.length(), versionId, resources, writer);
    }

    /** 清单变了就要重算派生列，且必须与写 {@code skill_resource} 同事务，否则行上的指纹对不上内容。 */
    private Pending replaceResources(
            DefinitionRow current, List<ResourceRow> resources, String operator) {
        return rewriteDefinition(
                current,
                metaOf(current, null, text(current.description()), current.executionEnabled()),
                text(current.contentHash()),
                current.contentLength(),
                versionIdOf(current),
                resources,
                operator);
    }

    private Pending rewriteDefinition(
            DefinitionRow current,
            Meta meta,
            String contentHash,
            int contentLength,
            long versionId,
            List<ResourceRow> resources,
            String operator) {
        Pending pending =
                new Pending(
                        meta,
                        current.builtin(),
                        contentHash,
                        contentLength,
                        versionId,
                        resources,
                        current.revision() + 1,
                        operatorOrNull(operator));
        mapper.updateDefinition(
                current.skillId(),
                meta.description(),
                joinTags(meta.tags()),
                meta.version(),
                meta.executionEnabled(),
                pending.contentHash(),
                pending.contentLength(),
                pending.resources().size(),
                sumBytes(pending.resources()),
                resourceHashOf(pending.resources()),
                versionId,
                pending.revision(),
                pending.operator());
        return pending;
    }

    /**
     * 元信息以导入项目为准；普通保存只改正文与执行开关，标签/版本号沿用当前行——否则一次正文保存会
     * 静默清空 {@code tags} 与 {@code skill_version}。
     *
     * @return {@code metaJson} 为 {@code null} 表示版本行的 {@code meta_json} 保持原样
     */
    private static Meta metaOf(
            DefinitionRow locked,
            Map<String, Object> metadata,
            String description,
            boolean executionEnabled) {
        if (metadata != null) {
            return new Meta(
                    description,
                    SkillManifests.tags(metadata),
                    requireVersionLength(SkillManifests.version(metadata)),
                    executionEnabled,
                    JsonSupport.toJson(customMeta(metadata)));
        }
        return new Meta(
                description,
                locked == null ? List.of() : splitTags(locked.tags()),
                locked == null ? "" : text(locked.skillVersion()),
                executionEnabled,
                null);
    }

    /** 写路径唯一的行读取方式：拿到行锁后才能分配 version_no、递增 revision。 */
    private DefinitionRow lockRow(
            String skillId, String expectedRevision, String missingMessage) {
        DefinitionRow row = mapper.lockDefinition(skillId);
        if (row == null) {
            throw new PayrollException(missingMessage);
        }
        requireRevision(row.revision(), expectedRevision);
        return row;
    }

    private static void requireRevision(Long actual, String expected) {
        if (expected == null || expected.isBlank()) {
            return;
        }
        String value = actual == null ? "" : String.valueOf(actual);
        if (!value.equals(expected)) {
            throw new PayrollConflictException("配置已被他人修改，请刷新后重试", value);
        }
    }

    private long insertVersion(
            String skillId,
            int versionNo,
            String body,
            String contentHash,
            String metaJson,
            String changeNote,
            String operator) {
        VersionInsert insert =
                new VersionInsert(
                        skillId,
                        versionNo,
                        body,
                        metaJson,
                        contentHash,
                        body.length(),
                        requireChangeNote(changeNote),
                        operatorOrNull(operator));
        mapper.insertVersion(insert);
        if (insert.versionId() <= 0) {
            throw new PayrollException("技能版本写入后未取到 version_id：" + skillId);
        }
        return insert.versionId();
    }

    private int nextVersionNo(String skillId) {
        Integer max = mapper.selectMaxVersionNo(skillId);
        return max == null ? 1 : max + 1;
    }

    private String selectMetaJson(long versionId) {
        String json = mapper.selectMetaJson(versionId);
        return json == null ? EMPTY_META_JSON : text(json);
    }

    private VersionBodyRow requireVersionBody(long versionId, String missingMessage) {
        VersionBodyRow row = mapper.selectVersionBody(versionId);
        if (row == null) {
            throw new PayrollException(missingMessage);
        }
        return row;
    }

    private List<ResourceRow> writeResources(
            long versionId, String skillId, List<BlobWrite> blobs, String blobLocation) {
        List<ResourceRow> refs = new ArrayList<>(blobs.size());
        for (BlobWrite blob : blobs) {
            mapper.insertResource(
                    versionId,
                    skillId,
                    blob.path(),
                    blob.sha256(),
                    blob.sizeBytes(),
                    blob.mediaType());
            mapper.upsertBlob(
                    blob.sha256(),
                    blob.storageKey(),
                    blob.sizeBytes(),
                    blob.mediaType(),
                    blobLocation);
            refs.add(
                    new ResourceRow(
                            blob.path(),
                            blob.sha256(),
                            blob.sizeBytes(),
                            blob.mediaType(),
                            false));
        }
        return refs;
    }

    private List<ResourceRow> rebuildResources(
            long versionId, String skillId, List<BlobWrite> blobs, String blobLocation) {
        // 整包替换：被移除文件的字节留给保留期巡检，避免在这里判断跨版本引用。
        mapper.deleteResourcesOfVersion(versionId);
        return writeResources(versionId, skillId, blobs, blobLocation);
    }

    private List<ResourceRow> copyResources(long fromVersionId, long toVersionId) {
        mapper.copyResources(toVersionId, fromVersionId);
        return normalize(mapper.selectResources(toVersionId));
    }

    private LockedPublishRow lockPublish(long requestId) {
        LockedPublishRow pending = mapper.lockPublishRequest(requestId);
        if (pending == null) {
            throw new PayrollNotFoundException("待审发布请求不存在或已处理：" + requestId);
        }
        return pending;
    }

    private void markReviewed(long requestId, String state, String actor, String note) {
        int updated = mapper.markPublishReviewed(state, actor, note, requestId);
        if (updated == 0) {
            throw new PayrollConflictException(
                    "发布请求已被处理，请刷新后重试", String.valueOf(requestId));
        }
    }

    private static void requireBlobsPresent(
            String skillId, int versionNo, List<ResourceRow> resources, BlobPresence presence) {
        if (presence == null || resources.isEmpty()) {
            return;
        }
        for (ResourceRow ref : resources) {
            if (!presence.present(text(ref.sha256()))) {
                throw new PayrollException(
                        "技能 " + skillId + " 的 v" + versionNo + " 文件字节缺失：" + ref.path());
            }
        }
    }

    static SkillPublishRequest toRequest(PublishViewRow row) {
        return new SkillPublishRequest(
                row.requestId(),
                row.skillId(),
                row.targetVersionNo() == null ? 0 : row.targetVersionNo(),
                row.currentVersionNo() == null ? 0 : row.currentVersionNo(),
                text(row.contentHash()),
                text(row.targetDescription()),
                row.targetExecutionEnabled(),
                text(row.state()),
                text(row.changeNote()),
                text(row.submittedBy()),
                millis(row.submittedAt()),
                text(row.reviewedBy()),
                millis(row.reviewedAt()),
                text(row.reviewNote()),
                text(row.revision()));
    }

    private static long versionIdOf(DefinitionRow row) {
        return row.currentVersionId() == null ? 0L : row.currentVersionId();
    }

    private static long millis(LocalDateTime time) {
        return time == null ? 0L : time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /**
     * {@code sha256} 在 DDL 里是 {@code CHAR(64)}：H2 会按列宽补空格返回，MySQL 不补。
     * 旧实现落库前就 {@code trim()} 过，这里统一归一，避免同一哈希在 H2 上比对失败。
     */
    private static List<ResourceRow> normalize(List<ResourceRow> rows) {
        if (rows.isEmpty()) {
            return rows;
        }
        List<ResourceRow> normalized = new ArrayList<>(rows.size());
        for (ResourceRow row : rows) {
            normalized.add(
                    new ResourceRow(
                            row.path(),
                            text(row.sha256()),
                            row.sizeBytes(),
                            text(row.mediaType()),
                            row.binary()));
        }
        return normalized;
    }

    private static long sumBytes(List<ResourceRow> refs) {
        long total = 0L;
        for (ResourceRow ref : refs) {
            total += ref.sizeBytes();
        }
        return total;
    }

    /** 库侧的资源指纹：blob 的 sha256 与 {@link SkillManifests#contentHash} 同算法，可直接聚合。 */
    private static String resourceHashOf(List<ResourceRow> refs) {
        Map<String, String> hashes = new LinkedHashMap<>();
        refs.forEach(ref -> hashes.put(ref.path(), ref.sha256()));
        return SkillManifests.resourceHashOf(hashes);
    }

    private static String joinTags(List<String> tags) {
        String value = String.join(",", tags == null ? List.of() : tags);
        if (value.length() > MAX_TAGS_CHARS) {
            throw new PayrollException("技能标签总长不能超过 " + MAX_TAGS_CHARS + " 个字符");
        }
        return value;
    }

    /** 版本号会渲染进系统提示词的目录行，截断等于悄悄改提示词，只能报错。 */
    private static String requireVersionLength(String version) {
        if (version.length() > MAX_VERSION_CHARS) {
            throw new PayrollException("技能版本号不能超过 " + MAX_VERSION_CHARS + " 个字符");
        }
        return version;
    }

    /**
     * {@code change_note} 列宽 200，静默截断会让读者以为说明被完整保存，所以超限直接报错。
     */
    private static String requireChangeNote(String changeNote) {
        if (changeNote == null || changeNote.isBlank()) {
            return "";
        }
        String trimmed = changeNote.trim();
        if (trimmed.length() > MAX_CHANGE_NOTE_CHARS) {
            throw new PayrollException(
                    "变更说明过长（" + trimmed.length() + " 字符），上限 " + MAX_CHANGE_NOTE_CHARS + " 字符");
        }
        return trimmed;
    }

    private static List<String> splitTags(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> tags = new ArrayList<>();
        for (String piece : value.split(",")) {
            String tag = piece.trim();
            if (!tag.isEmpty() && !tags.contains(tag)) {
                tags.add(tag);
            }
        }
        return List.copyOf(tags);
    }

    private static Map<String, Object> customMeta(Map<String, Object> metadata) {
        Map<String, Object> custom = new LinkedHashMap<>();
        if (metadata != null) {
            metadata.forEach(
                    (key, value) -> {
                        if (key != null && value != null && !COLUMNAR_META_KEYS.contains(key)) {
                            custom.put(key, value);
                        }
                    });
        }
        return custom;
    }

    private static String operatorOrNull(String operator) {
        return operator == null || operator.isBlank() ? null : operator.trim();
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static PayrollUnavailableException unavailable(String action, DataAccessException cause) {
        return new PayrollUnavailableException(action + "：" + cause.getMessage(), cause);
    }
}
