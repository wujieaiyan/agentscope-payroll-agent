package io.agentscope.examples.payroll.skill;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.mapper.SkillMapper;
import io.agentscope.examples.payroll.db.mapper.SkillMapper.DefinitionRow;
import io.agentscope.examples.payroll.db.support.DbMappers;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

/**
 * {@link SkillStore} 的库实现（规格 §5/§8/§9）：正文进 {@code skill_version}，文件字节进 {@link
 * SkillBlobStore}，清单与派生列进 {@code skill_definition}，管理台读写与运行期读共用同一套 Mapper。
 *
 * <p>读路径全部走 {@link SkillMapper}；写路径先在事务外把文件字节落盘，再把指针登记交给独立事务组件
 * {@link SkillWriteDao}。blob 介质 IO 因此不再出现在事务体内，回滚后的补偿清理留在本类。
 *
 * <p>命名说明：规格 §19 把这一步写作 {@code JdbcSkillRepository}，但本类实现的是管理面端口 {@link
 * SkillStore}，而 {@code *SkillRepository} 后缀已被 {@code AgentSkillRepository} 的实现占用
 * （{@code NacosSkillRepository} 与 P0-4 的 {@code DbSkillRepository}），故按端口命名为 Store。
 */
public final class JdbcSkillStore implements SkillStore, SkillRuntimeReader {

    public static final String SOURCE_DB = "db";

    /** 一条 {@code IN (...)} 语句的参数上限，不是技能数上限（§7）。 */
    private static final int MAX_IN_PARAMS = 500;

    private static final Logger log = LoggerFactory.getLogger(JdbcSkillStore.class);

    private static final String MEDIA_TYPE_TEXT = "text/plain";

    /** {@code skill_version.change_note} 的列宽，与规格 §9.2 的「≤200 字符」同源。 */
    private static final int MAX_CHANGE_NOTE_CHARS = 200;

    private static final TypeReference<LinkedHashMap<String, Object>> META_JSON =
            new TypeReference<>() {};

    /** 管理台 DTO 需要的行 + 写路径需要的定位信息；正文与资源字节不在此列。 */
    public record Row(
            String id,
            String description,
            List<String> tags,
            String version,
            boolean builtin,
            boolean executionEnabled,
            String contentHash,
            int contentLength,
            int resourceCount,
            String resourceHash,
            long versionId,
            long revision,
            long updatedAt) {}

    /** {@code skill_resource} 的一行：清单在库，字节在介质。 */
    public record ResourceRef(
            String path, String sha256, long sizeBytes, String mediaType, boolean binary) {}

    /** 列表摘要行：定义行 + 当前版本号/元信息，setup 判定结果由批量查询补齐。 */
    private record SummaryRow(
            String id,
            String description,
            boolean builtin,
            int contentLength,
            int resourceCount,
            long updatedAt,
            String updatedBy,
            long revision,
            long versionId,
            int versionNo,
            String metaJson) {}

    /** 定义行的溯源列；与 {@link Row} 分开查，避免目录快照多读三列。 */
    private record Provenance(String createdBy, long createdAt, String updatedBy) {}

    /** 正文 + 已解析的 {@code meta_json}；文件字节不在此列。 */
    private record VersionText(String body, Map<String, Object> customMeta) {}

    private final PayrollDatabase database;
    private final SkillMapper mapper;
    private final SkillWriteDao writeDao;
    private final SkillBlobStore blobStore;
    private final SkillFileSettings fileSettings;

    private volatile long lastSuccessfulListAt;

    public JdbcSkillStore(PayrollDatabase database, SkillBlobStore blobStore) {
        this(database, blobStore, SkillFileSettings.fromEnvironment());
    }

    public JdbcSkillStore(
            PayrollDatabase database, SkillBlobStore blobStore, SkillFileSettings fileSettings) {
        this(database, blobStore, fileSettings, DbMappers.forDatabase(database));
    }

    private JdbcSkillStore(
            PayrollDatabase database,
            SkillBlobStore blobStore,
            SkillFileSettings fileSettings,
            DbMappers dbMappers) {
        this(
                database,
                dbMappers.mapper(SkillMapper.class),
                dbMappers.skillWriteDao(),
                blobStore,
                fileSettings);
    }

    public JdbcSkillStore(
            PayrollDatabase database,
            SkillMapper mapper,
            SkillWriteDao writeDao,
            SkillBlobStore blobStore,
            SkillFileSettings fileSettings) {
        this.database = database;
        this.mapper = mapper;
        this.writeDao = writeDao;
        this.blobStore = blobStore;
        this.fileSettings = fileSettings == null ? SkillFileSettings.defaults() : fileSettings;
    }

    /**
     * db 源的可写性等价于数据库可用；库不可用时真正的读写会抛 {@link PayrollUnavailableException}，
     * 这里不再额外探测一次（每次管理请求多一次往返，结论还不比异常更准）。
     */
    @Override
    public boolean writable() {
        return true;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public long lastSuccessfulListAt() {
        return lastSuccessfulListAt;
    }

    @Override
    public String location() {
        return (database.isMysql() ? "mysql:" : "h2:") + "skill_definition";
    }

    /** 字节介质位置，供健康检查与排错展示。 */
    public String blobLocation() {
        return blobStore.location();
    }

    /**
     * 目录 + 尚未落库的内置技能。与 {@link NacosSkillRegistry#list()} 同形：三个角色技能即使还没入库
     * 也必须出现在列表里，否则切到 db 源的第一天技能页会少掉内置项。
     */
    @Override
    public List<SkillSummary> list() {
        Map<String, Row> remaining = new LinkedHashMap<>();
        catalog().forEach(row -> remaining.put(row.id(), row));
        List<SkillSummary> summaries = new ArrayList<>(remaining.size() + RoleSkills.ids().size());
        for (String id : RoleSkills.ids()) {
            Row row = remaining.remove(id);
            summaries.add(row == null ? builtinSummary(id) : summary(row));
        }
        remaining.values().forEach(row -> summaries.add(summary(row)));
        return List.copyOf(summaries);
    }

    /**
     * 列表页专用：比 {@link #list()} 多版本号、写入者与 setup 判定，只多一次批量资源查询。
     * 内置技能（库里还没有行）按「来源无法判定」返回：版本号 {@code null}、数据需求 {@code null}。
     */
    @Override
    public List<SkillSummary> summaries() {
        Map<String, SummaryRow> byId = new LinkedHashMap<>();
        Map<String, Set<String>> setupPaths;
        try {
            for (SkillMapper.SummaryRow row : mapper.selectSummaries()) {
                SummaryRow mapped = toSummaryRow(row);
                byId.put(mapped.id(), mapped);
            }
            setupPaths = byId.isEmpty() ? Map.of() : loadSetupPaths(List.copyOf(byId.keySet()));
        } catch (DataAccessException e) {
            throw unavailable("读取技能摘要失败", e);
        }
        Map<String, Set<String>> loaded = setupPaths;
        List<SkillSummary> result = new ArrayList<>(byId.size() + RoleSkills.ids().size());
        Set<String> seen = new LinkedHashSet<>();
        for (String id : RoleSkills.ids()) {
            SummaryRow row = byId.get(id);
            result.add(row == null ? builtinSummary(id) : summary(row, loaded.get(id)));
            seen.add(id);
        }
        byId.values().stream()
                .filter(row -> !seen.contains(row.id()))
                .forEach(row -> result.add(summary(row, loaded.get(row.id()))));
        return List.copyOf(result);
    }

    private Map<String, Set<String>> loadSetupPaths(List<String> skillIds) {
        Map<String, Set<String>> bySkill = new LinkedHashMap<>();
        for (int from = 0; from < skillIds.size(); from += MAX_IN_PARAMS) {
            List<String> chunk =
                    skillIds.subList(from, Math.min(from + MAX_IN_PARAMS, skillIds.size()));
            for (SkillMapper.SetupPathRow row :
                    mapper.selectSetupPaths(chunk, SkillFilePackage.SETUP_SH)) {
                bySkill.computeIfAbsent(row.skillId(), ignored -> new LinkedHashSet<>())
                        .add(row.path());
            }
        }
        return bySkill;
    }

    /** 当前版本的文件路径 → sha256；技能不存在或文件包停用时为空。 */
    @Override
    public Map<String, String> resourceHashes(String id) {
        String skillId = SkillIds.normalize(id);
        try {
            DefinitionRow row = mapper.selectDefinition(skillId);
            if (row == null || !fileSettings.enabled()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(
                    hashByPath(normalize(mapper.selectResources(versionIdOf(row)))));
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + skillId + " 的文件指纹失败", e);
        }
    }

    @Override
    public SkillVersionContent versionContent(String id, int versionNo) {
        String skillId = SkillIds.normalize(id);
        try {
            DefinitionRow row = mapper.selectDefinition(skillId);
            if (row == null) {
                throw new PayrollNotFoundException("技能不存在：" + skillId);
            }
            SkillMapper.VersionAtRow version = mapper.selectVersionAt(skillId, versionNo);
            if (version == null) {
                throw new PayrollNotFoundException("版本不存在：v" + versionNo);
            }
            List<ResourceRef> refs =
                    fileSettings.enabled()
                            ? normalize(mapper.selectResources(version.versionId()))
                            : List.of();
            return new SkillVersionContent(
                    version.versionNo(),
                    version.bodyMd(),
                    text(version.changeNote()),
                    text(version.createdBy()),
                    millis(version.createdAt()),
                    version.contentLength(),
                    version.versionId() == versionIdOf(row),
                    summaries(refs));
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + skillId + " 的版本 v" + versionNo + " 失败", e);
        }
    }

    private static SummaryRow toSummaryRow(SkillMapper.SummaryRow row) {
        return new SummaryRow(
                row.skillId(),
                text(row.description()),
                row.builtin(),
                row.contentLength(),
                row.resourceCount(),
                millis(row.updatedAt()),
                text(row.updatedBy()),
                row.revision(),
                row.currentVersionId() == null ? 0L : row.currentVersionId(),
                row.versionNo() == null ? 0 : row.versionNo(),
                text(row.metaJson()));
    }

    /** 目录单查询：不带正文、不读 blob（§5.2 的红线：装配单个技能的全部资源不得拖慢整张目录）。 */
    @Override
    public List<Row> catalog() {
        long started = System.nanoTime();
        List<Row> rows = null;
        try {
            List<DefinitionRow> loaded = mapper.selectCatalog();
            List<Row> mapped = new ArrayList<>(loaded.size());
            for (DefinitionRow row : loaded) {
                mapped.add(toRow(row));
            }
            rows = List.copyOf(mapped);
            lastSuccessfulListAt = System.currentTimeMillis();
            return rows;
        } catch (DataAccessException e) {
            throw unavailable("读取技能目录失败", e);
        } finally {
            SkillMetrics.catalogBuilt(SOURCE_DB, System.nanoTime() - started);
            SkillMetrics.catalogQueried(SOURCE_DB, rows == null ? -1L : rows.size());
        }
    }

    /** 单行目录，语义与 {@link #catalog()} 一致（含文件包停用时的指纹归零）。 */
    @Override
    public Optional<Row> find(String id) {
        String skillId = SkillIds.normalize(id);
        try {
            return Optional.ofNullable(mapper.selectDefinition(skillId)).map(this::toRow);
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + skillId + " 失败", e);
        }
    }

    /** 当前版本正文。缺失即报错：空正文会让智能体带着半句话上岗。 */
    public String bodyOf(Row row) {
        try {
            SkillMapper.VersionBodyRow version = mapper.selectVersionBody(row.versionId());
            if (version == null) {
                throw new PayrollException("技能正文缺失：" + row.id());
            }
            return version.bodyMd();
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + row.id() + " 正文失败", e);
        }
    }

    /** 当前版本的文件清单；文件包开关关闭时为空，与 Nacos 源的 kill-switch 语义一致。 */
    public List<ResourceRef> resourcesOf(Row row) {
        if (!fileSettings.enabled()) {
            return List.of();
        }
        try {
            return normalize(mapper.selectResources(row.versionId()));
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + row.id() + " 文件清单失败", e);
        }
    }

    /** 按清单取字节并解码为文本；字节缺失直接报错，不返回脏数据也不回落其他存储。 */
    public Map<String, String> contents(String skillId, List<ResourceRef> refs) {
        if (refs.isEmpty()) {
            return Map.of();
        }
        Set<String> shas = new LinkedHashSet<>();
        refs.forEach(ref -> shas.add(ref.sha256()));
        return decode(skillId, refs, blobStore.getAll(shas));
    }

    /**
     * 运行期批量装配（规格 §7）：整批正文与元信息两次 {@code IN} 查询、整批字节一次
     * {@link SkillBlobStore#getAll}，代价与技能个数无关，只与查询条数有关。
     *
     * <p>目录阶段读不到正文与字节是红线（§5.2），因此这里只被 {@link DbSkillRepository} 的正文
     * 装配路径调用，{@link #catalog()} 与 {@link #list()} 都不走本方法。
     */
    @Override
    public Map<String, Runtime> runtimeData(Collection<Row> rows) {
        Map<Long, Row> byVersion = new LinkedHashMap<>();
        if (rows != null) {
            for (Row row : rows) {
                if (row != null) {
                    byVersion.putIfAbsent(row.versionId(), row);
                }
            }
        }
        if (byVersion.isEmpty()) {
            return Map.of();
        }
        List<Long> versionIds = List.copyOf(byVersion.keySet());
        Map<Long, VersionText> versions = new LinkedHashMap<>();
        Map<Long, List<ResourceRef>> resources = new LinkedHashMap<>();
        try {
            for (int from = 0; from < versionIds.size(); from += MAX_IN_PARAMS) {
                List<Long> chunk =
                        versionIds.subList(from, Math.min(versionIds.size(), from + MAX_IN_PARAMS));
                for (SkillMapper.VersionTextRow version : mapper.selectVersionsByIds(chunk)) {
                    versions.put(
                            version.versionId(),
                            new VersionText(
                                    version.bodyMd(),
                                    parseCustomMeta(version.versionId(), version.metaJson())));
                }
                if (fileSettings.enabled()) {
                    for (SkillMapper.VersionResourceRow resource :
                            mapper.selectResourcesByIds(chunk)) {
                        resources
                                .computeIfAbsent(resource.versionId(), ignored -> new ArrayList<>())
                                .add(toStringRef(resource));
                    }
                }
            }
        } catch (DataAccessException e) {
            throw unavailable("批量读取技能正文失败", e);
        }
        List<ResourceRef> refs = resources.values().stream().flatMap(List::stream).toList();
        Map<String, byte[]> blobs =
                refs.isEmpty() ? Map.of() : blobStore.getAll(distinctShas(refs));
        Map<String, Runtime> results = new LinkedHashMap<>();
        for (Row row : byVersion.values()) {
            VersionText versionText = versions.get(row.versionId());
            if (versionText == null) {
                // 定义行还在、版本行已被并发删除：按「该技能不存在」返回，让其他来源兜住这一轮。
                log.warn("[Skill] 技能 {} 的版本行 {} 读不到，本轮跳过", row.id(), row.versionId());
                continue;
            }
            results.put(
                    row.id(),
                    new Runtime(
                            versionText.body(),
                            metadataOf(row, versionText.customMeta()),
                            decode(
                                    row.id(),
                                    resources.getOrDefault(row.versionId(), List.of()),
                                    blobs)));
        }
        return Collections.unmodifiableMap(results);
    }

    /** 已取到字节时按清单顺序解码；缺字节报错的文案与 {@link #contents} 同一条，两条读路径不分叉。 */
    private static Map<String, String> decode(
            String skillId, List<ResourceRef> refs, Map<String, byte[]> blobs) {
        Map<String, String> contents = new LinkedHashMap<>();
        for (ResourceRef ref : refs) {
            byte[] bytes = blobs.get(ref.sha256());
            if (bytes == null) {
                // 带上技能 id：整批装配时一个 blob 读不回会抛在最前面那条技能上，只有路径的话运维
                // 无从判断是单条脏数据还是 PAYROLL_SKILL_BLOB_ROOT 指错了目录。
                throw new PayrollException("技能资源缺失：" + skillId + "/" + ref.path());
            }
            contents.put(ref.path(), new String(bytes, StandardCharsets.UTF_8));
        }
        return Collections.unmodifiableMap(contents);
    }

    private static Set<String> distinctShas(List<ResourceRef> refs) {
        Set<String> shas = new LinkedHashSet<>();
        refs.forEach(ref -> shas.add(ref.sha256()));
        return shas;
    }

    /**
     * 跨实例失效轮询用的目录指纹（§9.1）：全表 {@code skill_id:revision} 排序后取哈希，
     * 与 {@code JdbcAgentDefinitionRepository} 的聚合口径同构。
     */
    @Override
    public CatalogFingerprint fingerprint() {
        try {
            StringBuilder raw = new StringBuilder();
            long lastWrite = 0L;
            for (SkillMapper.AggregateRevisionRow row : mapper.selectAggregateRevision()) {
                raw.append(row.skillId()).append(':').append(row.revision()).append('\n');
                lastWrite = Math.max(lastWrite, millis(row.updatedAt()));
            }
            return new CatalogFingerprint(SkillManifests.contentHash(raw.toString()), lastWrite);
        } catch (DataAccessException e) {
            throw unavailable("读取技能目录指纹失败", e);
        }
    }

    @Override
    public SkillDetail detail(String id) {
        String skillId = SkillIds.normalize(id);
        try {
            DefinitionRow found = mapper.selectDefinition(skillId);
            if (found == null) {
                return builtinDetail(skillId);
            }
            Row row = toRow(found);
            List<ResourceRef> refs =
                    fileSettings.enabled()
                            ? normalize(mapper.selectResources(row.versionId()))
                            : List.of();
            SkillMapper.VersionBodyRow version = mapper.selectVersionBody(row.versionId());
            if (version == null) {
                throw new PayrollException("技能正文缺失：" + skillId);
            }
            Map<String, Object> custom =
                    parseCustomMeta(row.versionId(), mapper.selectMetaJson(row.versionId()));
            SkillMapper.ProvenanceRow raw = mapper.selectProvenance(skillId);
            Provenance provenance =
                    raw == null
                            ? new Provenance("", 0L, "")
                            : new Provenance(
                                    text(raw.createdBy()),
                                    millis(raw.createdAt()),
                                    text(raw.updatedBy()));
            return new SkillDetail(
                    skillId,
                    row.description(),
                    version.bodyMd(),
                    SOURCE_DB,
                    row.builtin(),
                    row.builtin(),
                    provenance.createdAt(),
                    row.updatedAt(),
                    summaries(refs),
                    row.executionEnabled(),
                    metadataOf(row, custom),
                    String.valueOf(row.revision()),
                    version.versionNo(),
                    provenance.createdBy(),
                    provenance.updatedBy(),
                    needsData(custom, refs));
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + skillId + " 失败", e);
        }
    }

    @Override
    public List<SkillFilePackage.Summary> files(String id) {
        String skillId = SkillIds.normalize(id);
        try {
            DefinitionRow row = mapper.selectDefinition(skillId);
            if (row == null || !fileSettings.enabled()) {
                return List.of();
            }
            return summaries(normalize(mapper.selectResources(versionIdOf(row))));
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + skillId + " 文件列表失败", e);
        }
    }

    @Override
    public String fileContent(String id, String path) {
        String skillId = SkillIds.normalize(id);
        String normalized = SkillFilePackage.normalizePath(path);
        Row row = find(skillId).orElseThrow(() -> new PayrollException("技能不存在或未落库：" + skillId));
        ResourceRef ref =
                resourcesOf(row).stream()
                        .filter(candidate -> candidate.path().equals(normalized))
                        .findFirst()
                        .orElseThrow(() -> new PayrollException("文件不存在：" + normalized));
        return contents(skillId, List.of(ref)).get(normalized);
    }

    /**
     * 版本时间线（§13）：技能没有落库行时返回空列表而不是报错——内置技能在库里本来就没有版本行。
     * {@code current} 按定义行的 {@code current_version_id} 判定，不按 {@code version_no} 最大：
     * 回滚会追加更大的序号，但指针任何时候都只有一条行能被它指到。
     */
    @Override
    public List<SkillVersion> versions(String id) {
        String skillId = SkillIds.normalize(id);
        try {
            DefinitionRow row = mapper.selectDefinition(skillId);
            if (row == null) {
                return List.of();
            }
            long currentVersionId = versionIdOf(row);
            List<SkillVersion> versions = new ArrayList<>();
            for (SkillMapper.TimelineRow entry : mapper.selectVersionTimeline(skillId)) {
                versions.add(
                        new SkillVersion(
                                entry.versionNo(),
                                text(entry.changeNote()),
                                entry.contentLength(),
                                text(entry.createdBy()),
                                millis(entry.createdAt()),
                                entry.versionId() == currentVersionId));
            }
            return List.copyOf(versions);
        } catch (DataAccessException e) {
            throw unavailable("读取技能 " + skillId + " 的版本历史失败", e);
        }
    }

    @Override
    public SkillSummary create(
            String id, String description, String content, boolean executionEnabled) {
        return create(id, description, content, executionEnabled, "");
    }

    @Override
    public SkillSummary create(
            String id,
            String description,
            String content,
            boolean executionEnabled,
            String operator) {
        String skillId = SkillIds.normalize(id);
        if (find(skillId).isPresent()) {
            throw new PayrollException("技能已存在：" + skillId);
        }
        return write(
                skillId,
                description,
                content,
                executionEnabled,
                null,
                List.of(),
                false,
                null,
                true,
                "",
                operator);
    }

    @Override
    public SkillSummary update(
            String id, String description, String content, boolean executionEnabled) {
        return update(id, description, content, executionEnabled, null);
    }

    /**
     * 带乐观并发的保存：{@code expectedRevision} 为空串/null 表示不做并发检查（行锁照旧），
     * 与库内当前 revision 不一致抛 {@link PayrollConflictException}。端口把它做成默认方法，
     * 是为了让没有行级 revision 的 Nacos 源不必实现一组空重载。
     */
    @Override
    public SkillSummary update(
            String id,
            String description,
            String content,
            boolean executionEnabled,
            String expectedRevision) {
        return update(id, description, content, executionEnabled, expectedRevision, "", "");
    }

    /** 同 {@link #update(String, String, String, boolean, String)}，并把「变更说明」落到版本行。 */
    @Override
    public SkillSummary update(
            String id,
            String description,
            String content,
            boolean executionEnabled,
            String expectedRevision,
            String changeNote) {
        return update(
                id, description, content, executionEnabled, expectedRevision, changeNote, "");
    }

    /**
     * 管理台保存的完整形状：三个尾部参数各归各的列，串位就是「把变更说明写进了操作者」，
     * 所以只在 {@code write} 末尾按 operator 收口，版本行与定义行都由它归一。
     */
    @Override
    public SkillSummary update(
            String id,
            String description,
            String content,
            boolean executionEnabled,
            String expectedRevision,
            String changeNote,
            String operator) {
        return write(
                SkillIds.normalize(id),
                description,
                content,
                executionEnabled,
                null,
                List.of(),
                false,
                expectedRevision,
                false,
                changeNote,
                operator);
    }

    /**
     * 回滚（§9.2）：追加一条正文与清单都复用目标版本的新版本行，再把 {@code current_version_id} 移过去，
     * 历史行一字不改。序号因此单调递增——「回到 v2」在库里是新增一条 v5，而不是把指针拨回去重写历史。
     */
    @Override
    public SkillSummary rollback(String id, int versionNo, String expectedRevision) {
        return rollback(id, versionNo, expectedRevision, "");
    }

    @Override
    public SkillSummary rollback(
            String id, int versionNo, String expectedRevision, String operator) {
        String skillId = SkillIds.normalize(id);
        SkillWriteDao.WriteResult result =
                writeDao.rollback(
                        new SkillWriteDao.RollbackCommand(
                                skillId, versionNo, expectedRevision, operator, presence()));
        SkillRepositories.invalidateShared();
        log.info("[Skill] 已把技能 {} 回滚到 v{}", skillId, versionNo);
        return summary(rowOf(skillId, result));
    }

    /**
     * 暂存发布（G4）：正文追加新版本行、清单复用当前版本，但<b>不动</b> {@code current_version_id}
     * 与定义行 {@code revision}——运行期只认指针，所以审批前线上看不到新正文（§4.4）。
     */
    @Override
    public SkillPublishRequest stagePublish(
            String id,
            String description,
            String content,
            boolean executionEnabled,
            String expectedRevision,
            String changeNote,
            String operator) {
        String skillId = SkillIds.normalize(id);
        String submitter = requireActor(operator, "提交发布需要登录身份");
        String cleanDescription = SkillContentRules.cleanDescription(description);
        String cleanContent = SkillContentRules.requireBody(content);
        String contentHash = SkillManifests.contentHash(cleanContent);
        String targetDescription =
                cleanDescription.isBlank() && RoleSkills.ids().contains(skillId)
                        ? RoleSkills.description(skillId)
                        : cleanDescription;
        String note = requireChangeNote(changeNote);
        SkillWriteDao.PublishOutcome outcome =
                writeDao.stagePublish(
                        new SkillWriteDao.StageCommand(
                                skillId,
                                targetDescription,
                                cleanContent,
                                contentHash,
                                executionEnabled,
                                expectedRevision,
                                note,
                                submitter));
        SkillMetrics.publishPending(outcome.pendingCount());
        // 指针没动，运行期读到的仍是旧版本：这里刻意不调用 invalidateShared。
        log.info(
                "[Skill] 技能 {} 已暂存待审 v{}（提交人 {}）",
                skillId,
                outcome.request().targetVersionNo(),
                submitter);
        return outcome.request();
    }

    @Override
    public List<SkillPublishRequest> publishRequests() {
        try {
            return List.copyOf(
                    mapper.selectPendingRequests().stream().map(SkillWriteDao::toRequest).toList());
        } catch (DataAccessException e) {
            throw unavailable("读取技能发布待审列表失败", e);
        }
    }

    /**
     * 审批通过：同事务内置 {@code APPROVED} → 前移指针 → {@code revision + 1} → 释放待审名额。
     * bump revision 是硬要求，见 {@link SkillStore#approvePublish}。
     */
    @Override
    public SkillPublishRequest approvePublish(
            long requestId, String expectedRevision, String reviewer) {
        String actor = requireActor(reviewer, "审批发布需要登录身份");
        SkillWriteDao.PublishOutcome outcome =
                writeDao.approvePublish(
                        new SkillWriteDao.ApproveCommand(
                                requestId, expectedRevision, actor, presence()));
        SkillRepositories.invalidateShared();
        SkillMetrics.publishPending(outcome.pendingCount());
        log.info("[Skill] 发布请求 {} 已通过审批（技能 {}）", requestId, outcome.request().skillId());
        return outcome.request();
    }

    @Override
    public SkillPublishRequest rejectPublish(long requestId, String reviewer, String note) {
        String actor = requireActor(reviewer, "驳回发布需要登录身份");
        String reviewNote = requireChangeNote(note);
        if (reviewNote.isEmpty()) {
            throw new PayrollException("驳回发布必须填写原因");
        }
        SkillWriteDao.PublishOutcome outcome =
                writeDao.rejectPublish(new SkillWriteDao.RejectCommand(requestId, actor, reviewNote));
        SkillMetrics.publishPending(outcome.pendingCount());
        log.info("[Skill] 发布请求 {} 已驳回（技能 {}）", requestId, outcome.request().skillId());
        return outcome.request();
    }

    @Override
    public SkillPublishRequest withdrawPublish(long requestId, String operator) {
        String actor = requireActor(operator, "撤回发布需要登录身份");
        SkillWriteDao.PublishOutcome outcome =
                writeDao.withdrawPublish(new SkillWriteDao.WithdrawCommand(requestId, actor));
        SkillMetrics.publishPending(outcome.pendingCount());
        log.info("[Skill] 发布请求 {} 已由提交人撤回", requestId);
        return outcome.request();
    }

    @Override
    public List<SkillFilePackage.Summary> replaceFiles(
            String id, List<SkillFilePackage.SkillFile> files) {
        return replaceFiles(id, files, null);
    }

    /** 全量替换文件包：不追加正文版本（§9.2 版本只跟正文走），当前版本的清单行原地重建并重算指纹。 */
    @Override
    public List<SkillFilePackage.Summary> replaceFiles(
            String id, List<SkillFilePackage.SkillFile> files, String expectedRevision) {
        return replaceFiles(id, files, expectedRevision, "");
    }

    @Override
    public List<SkillFilePackage.Summary> replaceFiles(
            String id,
            List<SkillFilePackage.SkillFile> files,
            String expectedRevision,
            String operator) {
        String skillId = SkillIds.normalize(id);
        requireFilesEnabled();
        List<SkillFilePackage.SkillFile> clean = SkillFilePackage.normalizeAll(files, fileSettings);
        List<String> fresh = new ArrayList<>();
        List<SkillMapper.ResourceRow> rows;
        try {
            rows =
                    writeDao.replaceFiles(
                            new SkillWriteDao.FilesCommand(
                                    skillId,
                                    expectedRevision,
                                    operator,
                                    stageBlobs(clean, fresh),
                                    blobStore.location()));
        } catch (RuntimeException e) {
            cleanupBlobs(fresh);
            throw e;
        }
        SkillRepositories.invalidateShared();
        log.info("[Skill] 已更新技能 {} 的文件包（{} 个文件）", skillId, rows.size());
        return summaries(normalize(rows));
    }

    @Override
    public boolean deleteFile(String id, String path) {
        return deleteFile(id, path, null);
    }

    @Override
    public boolean deleteFile(String id, String path, String expectedRevision) {
        return deleteFile(id, path, expectedRevision, "");
    }

    @Override
    public boolean deleteFile(
            String id, String path, String expectedRevision, String operator) {
        String skillId = SkillIds.normalize(id);
        String normalized = SkillFilePackage.normalizePath(path);
        requireFilesEnabled();
        writeDao.deleteFile(
                new SkillWriteDao.DeleteFileCommand(skillId, normalized, expectedRevision, operator));
        SkillRepositories.invalidateShared();
        return true;
    }

    /**
     * 单文件写：只 upsert 目标路径那一行清单，其余文件不读不写，因此耗时不随文件数增长。
     * 先删同路径旧行再插入，等价于覆盖；新文件的删除命中 0 行，不影响结果。
     */
    @Override
    public List<SkillFilePackage.Summary> writeFile(
            String id, String path, String content, String expectedRevision, String operator) {
        String skillId = SkillIds.normalize(id);
        requireFilesEnabled();
        SkillFilePackage.SkillFile file =
                SkillFilePackage.normalizeAll(
                                List.of(new SkillFilePackage.SkillFile(path, content)), fileSettings)
                        .get(0);
        List<String> fresh = new ArrayList<>();
        List<SkillMapper.ResourceRow> rows;
        try {
            List<SkillWriteDao.BlobWrite> blobs = stageBlobs(List.of(file), fresh);
            rows =
                    writeDao.writeFile(
                            new SkillWriteDao.WriteFileCommand(
                                    skillId,
                                    file.path(),
                                    blobs.get(0),
                                    expectedRevision,
                                    operator,
                                    blobStore.location()));
        } catch (RuntimeException e) {
            cleanupBlobs(fresh);
            throw e;
        }
        SkillRepositories.invalidateShared();
        log.info("[Skill] 已写入技能 {} 的单文件 {}", skillId, file.path());
        return summaries(normalize(rows));
    }

    @Override
    public SkillSummary importProject(
            SkillProjectParser.ParsedProject project, boolean overwrite) {
        return importProject(project, overwrite, null, "");
    }

    @Override
    public SkillSummary importProject(
            SkillProjectParser.ParsedProject project,
            boolean overwrite,
            String expectedRevision,
            String operator) {
        return importProjectInternal(project, overwrite, expectedRevision, operator, null);
    }

    /**
     * 迁移导入专用（§11.2 规则 6）：Nacos 的执行开关存在 {@code <id>.md} 的 frontmatter 里，
     * 而端口沿用「已有行的开关」这一语义对新行只能取 {@code false}，直接导入会让开了沙箱的技能
     * 在切库后静默失去 {@code skill_run}。迁移没有人类操作者，所以 {@code operator} 传空串、
     * {@code created_by} 落 NULL——对账时能把「灌进来的」和「页面上改的」分开。
     */
    public SkillSummary importProjectForMigration(
            SkillProjectParser.ParsedProject project, boolean overwrite, Boolean executionEnabled) {
        return importProjectInternal(project, overwrite, null, "", executionEnabled);
    }

    /**
     * @param executionEnabledOverride {@code null} 表示按端口语义沿用已有行的执行开关
     * @param expectedRevision 行级令牌；{@code null}/空串跳过检查，不一致抛
     *     {@link PayrollConflictException} 且带 {@code currentRevision}——与上面「覆盖需要显式确认」
     *     那类 409 的区别就在有没有这个字段（§13-6）
     */
    private SkillSummary importProjectInternal(
            SkillProjectParser.ParsedProject project,
            boolean overwrite,
            String expectedRevision,
            String operator,
            Boolean executionEnabledOverride) {
        if (project == null) {
            throw new PayrollException("技能项目不能为空");
        }
        String skillId = SkillIds.normalize(project.id());
        Row existing = find(skillId).orElse(null);
        boolean builtin = RoleSkills.ids().contains(skillId);
        if ((builtin || existing != null) && !overwrite) {
            throw new PayrollConflictException("技能已存在：" + skillId + "；覆盖导入需要显式确认");
        }
        List<SkillFilePackage.SkillFile> files =
                SkillFilePackage.normalizeAll(project.files(), fileSettings);
        // 文件包停用时只写正文，并保留已有清单：与 Nacos 源同语义，开关回滚不需要清数据。
        boolean replaceResources = fileSettings.enabled();
        if (!replaceResources && !files.isEmpty()) {
            log.warn("[Skill] 技能文件包已停用，导入 {} 时只写正文", skillId);
        }
        boolean executionEnabled =
                executionEnabledOverride != null
                        ? executionEnabledOverride
                        : existing != null && existing.executionEnabled();
        return write(
                skillId,
                project.description(),
                project.body(),
                executionEnabled,
                project.metadata(),
                files,
                replaceResources,
                expectedRevision,
                true,
                "",
                operator);
    }

    @Override
    public boolean delete(String id) {
        return delete(id, null);
    }

    @Override
    public boolean delete(String id, String expectedRevision) {
        String skillId = SkillIds.normalize(id);
        writeDao.delete(new SkillWriteDao.DeleteCommand(skillId, expectedRevision));
        SkillRepositories.invalidateShared();
        log.info("[Skill] 已删除技能 {}", skillId);
        return true;
    }

    /**
     * 保存正文（可选同时替换文件包）：事务外先落盘文件字节，再由 {@link SkillWriteDao} 在单事务里
     * 写版本行、清单与派生列。
     */
    private SkillSummary write(
            String skillId,
            String rawDescription,
            String rawContent,
            boolean executionEnabled,
            Map<String, Object> metadata,
            List<SkillFilePackage.SkillFile> files,
            boolean replaceResources,
            String expectedRevision,
            boolean createIfMissing,
            String changeNote,
            String operator) {
        String cleanDescription = SkillContentRules.cleanDescription(rawDescription);
        String cleanContent = SkillContentRules.requireBody(rawContent);
        String contentHash = SkillManifests.contentHash(cleanContent);
        String description =
                cleanDescription.isBlank() && RoleSkills.ids().contains(skillId)
                        ? RoleSkills.description(skillId)
                        : cleanDescription;
        List<String> fresh = new ArrayList<>();
        SkillWriteDao.WriteResult result;
        try {
            List<SkillWriteDao.BlobWrite> blobs =
                    replaceResources ? stageBlobs(files, fresh) : List.of();
            result =
                    writeDao.write(
                            new SkillWriteDao.WriteCommand(
                                    skillId,
                                    description,
                                    cleanContent,
                                    contentHash,
                                    executionEnabled,
                                    metadata,
                                    replaceResources,
                                    blobs,
                                    changeNote,
                                    expectedRevision,
                                    createIfMissing,
                                    operator,
                                    blobStore.location()));
        } catch (RuntimeException e) {
            cleanupBlobs(fresh);
            throw e;
        }
        SkillRepositories.invalidateShared();
        log.info(
                "[Skill] 已保存技能 {}（{} 字，{} 个文件）",
                skillId,
                cleanContent.length(),
                result.resourceCount());
        return summary(rowOf(skillId, result));
    }

    /** 事务外把文件字节写进介质，返回只含指针的清单；本轮新写且此前不存在的 sha 记入 {@code fresh}。 */
    private List<SkillWriteDao.BlobWrite> stageBlobs(
            List<SkillFilePackage.SkillFile> files, List<String> fresh) {
        List<SkillWriteDao.BlobWrite> blobs = new ArrayList<>(files.size());
        for (SkillFilePackage.SkillFile file : files) {
            byte[] bytes = file.content().getBytes(StandardCharsets.UTF_8);
            String sha = SkillManifests.contentHash(file.content());
            // 先探一次存在性：已落盘的字节不是本轮产生的，回滚时不能删（别的版本正在引用它）。
            boolean isFresh = !blobStore.exists(sha);
            SkillBlobStore.BlobRef blob = blobStore.put(bytes, MEDIA_TYPE_TEXT);
            if (isFresh && !fresh.contains(blob.sha256())) {
                fresh.add(blob.sha256());
            }
            blobs.add(
                    new SkillWriteDao.BlobWrite(
                            file.path(),
                            blob.sha256(),
                            blob.storageKey(),
                            blob.sizeBytes(),
                            blob.mediaType()));
        }
        return blobs;
    }

    /**
     * 事务回滚后清理本轮新写、且没有任何清单行引用的 blob。
     *
     * <p>仍被引用的字节必须留下：另一节点可能已经提交了同一份内容。检查与删除之间还有毫秒级窗口，
     * 真发生时读取会明确报「技能资源缺失」，重新保存即可自愈；权威回收是 §14 的宽限期巡检。
     */
    private void cleanupBlobs(List<String> shas) {
        if (shas.isEmpty()) {
            return;
        }
        for (String sha : shas) {
            try {
                if (mapper.countResourceReferences(sha) > 0) {
                    continue;
                }
                blobStore.delete(sha);
            } catch (RuntimeException e) {
                log.warn("[Skill] 事务回滚后清理技能 blob 失败，留给保留期巡检：{}", e.getMessage());
            }
        }
    }

    /** 文件包停用时运行期不读清单，字节体检直接跳过。 */
    private SkillWriteDao.BlobPresence presence() {
        return fileSettings.enabled() ? blobStore::exists : null;
    }

    /** 写完成功后的行视图；{@code updatedAt} 取本机时刻，不值得为一个展示字段再查一次库。 */
    private static Row rowOf(String skillId, SkillWriteDao.WriteResult result) {
        return new Row(
                skillId,
                result.description(),
                result.tags(),
                result.version(),
                result.builtin(),
                result.executionEnabled(),
                result.contentHash(),
                result.contentLength(),
                result.resourceCount(),
                result.resourceHash(),
                result.versionId(),
                result.revision(),
                System.currentTimeMillis());
    }

    private static String requireActor(String operator, String message) {
        String actor = operatorOrNull(operator);
        if (actor == null) {
            throw new PayrollForbiddenException(message);
        }
        return actor;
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

    private void requireFilesEnabled() {
        if (!fileSettings.enabled()) {
            throw new PayrollException(
                    "技能文件包已停用（PAYROLL_SKILL_FILES_ENABLED=false），无法编辑文件");
        }
    }

    private static String operatorOrNull(String operator) {
        return operator == null || operator.isBlank() ? null : operator.trim();
    }

    /** setup 判定：声明了可用脚本才算需要数据；{@code meta_json} 坏掉时按未知（{@code null}）处理。 */
    private static Boolean needsData(Map<String, Object> meta, Set<String> setupPaths) {
        if (meta == null) {
            return null;
        }
        Object raw = meta.get("setup");
        return SkillInitRequirements.setupPath(
                        raw == null ? null : String.valueOf(raw),
                        setupPaths == null ? Set.of() : setupPaths)
                != null;
    }

    private static Boolean needsData(Map<String, Object> customMeta, List<ResourceRef> refs) {
        Object raw = customMeta.get("setup");
        Set<String> paths = new LinkedHashSet<>();
        refs.forEach(ref -> paths.add(ref.path()));
        return SkillInitRequirements.setupPath(
                        raw == null ? null : String.valueOf(raw), paths)
                != null;
    }

    /** 元信息解析失败不阻断读取：坏 {@code meta_json} 只让展示字段变空，正文照常可用。 */
    private static Map<String, Object> parseMeta(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) {
            return Map.of();
        }
        try {
            return JsonSupport.fromJson(metaJson, META_JSON);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> parseCustomMeta(long versionId, String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JsonSupport.fromJson(json, META_JSON);
        } catch (RuntimeException e) {
            log.warn("[Skill] 技能版本 {} 的 meta_json 无法解析，元信息按空处理：{}", versionId, e.getMessage());
            return Map.of();
        }
    }

    /** 详情用的元信息：拆列字段回填进 map，与 Nacos 解析出的 frontmatter 视图保持同形。 */
    private static Map<String, Object> metadataOf(Row row, Map<String, Object> custom) {
        Map<String, Object> metadata = new LinkedHashMap<>(custom);
        metadata.put("name", row.id());
        if (!row.description().isBlank()) {
            metadata.put("description", row.description());
        }
        if (!row.tags().isEmpty()) {
            metadata.put("tags", row.tags());
        }
        if (!row.version().isBlank()) {
            metadata.put("version", row.version());
        }
        if (row.executionEnabled()) {
            metadata.put(SkillExecutions.META_EXECUTION, Map.of("enabled", true));
        }
        // 保序：运行期装配直接把这张 map 交给 AgentSkill，Map.copyOf 的迭代顺序不稳定会让指纹抖。
        return Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    private static List<SkillFilePackage.Summary> summaries(List<ResourceRef> refs) {
        return refs.stream()
                .map(
                        ref ->
                                new SkillFilePackage.Summary(
                                        ref.path(),
                                        (int) ref.sizeBytes(),
                                        SkillFilePackage.kind(ref.path())))
                .toList();
    }

    /** 列表不回正文与字节，{@code fileCount} 直接取行上的 {@code resource_count}。 */
    private static SkillSummary summary(Row row) {
        return new SkillSummary(
                row.id(),
                row.description(),
                SOURCE_DB,
                row.builtin(),
                row.builtin(),
                row.updatedAt(),
                row.contentLength(),
                row.resourceCount(),
                String.valueOf(row.revision()));
    }

    /** 摘要行 + setup 判定；版本号与写入者直接来自定义行与当前版本行。 */
    private static SkillSummary summary(SummaryRow row, Set<String> setupPaths) {
        Map<String, Object> meta = parseMeta(row.metaJson());
        return new SkillSummary(
                row.id(),
                row.description(),
                SOURCE_DB,
                row.builtin(),
                row.builtin(),
                row.updatedAt(),
                row.contentLength(),
                row.resourceCount(),
                String.valueOf(row.revision()),
                row.versionNo(),
                row.updatedBy(),
                needsData(meta, setupPaths),
                meta == null ? null : SkillProjectParser.dataMaxBytes(meta));
    }

    private static SkillDetail builtinDetail(String skillId) {
        if (!RoleSkills.ids().contains(skillId)) {
            throw new PayrollException("技能不存在：" + skillId);
        }
        AgentSkill skill = RoleSkills.skill(skillId);
        return new SkillDetail(
                skillId,
                skill.getDescription(),
                skill.getSkillContent(),
                NacosSkillRegistry.SOURCE_BUILTIN,
                true,
                false,
                0L,
                List.of(),
                false,
                Map.of(),
                "",
                0);
    }

    private static SkillSummary builtinSummary(String skillId) {
        AgentSkill skill = RoleSkills.skill(skillId);
        return new SkillSummary(
                skillId,
                skill.getDescription(),
                NacosSkillRegistry.SOURCE_BUILTIN,
                true,
                false,
                0L,
                skill.getSkillContent().length(),
                0,
                "");
    }

    private Row toRow(DefinitionRow row) {
        return new Row(
                row.skillId(),
                text(row.description()),
                splitTags(row.tags()),
                text(row.skillVersion()),
                row.builtin(),
                row.executionEnabled(),
                text(row.contentHash()),
                row.contentLength(),
                row.resourceCount(),
                // 文件包停用运行期不装配资源，目录报出的指纹必须一起归零：
                // 指纹进智能体缓存，留着旧值等于让缓存与内容脱钩。
                fileSettings.enabled() ? text(row.resourceHash()) : "",
                versionIdOf(row),
                row.revision(),
                millis(row.updatedAt()));
    }

    private static long versionIdOf(DefinitionRow row) {
        return row.currentVersionId() == null ? 0L : row.currentVersionId();
    }

    private static List<ResourceRef> normalize(List<SkillMapper.ResourceRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<ResourceRef> normalized = new ArrayList<>(rows.size());
        for (SkillMapper.ResourceRow row : rows) {
            normalized.add(
                    new ResourceRef(
                            row.path(),
                            text(row.sha256()),
                            row.sizeBytes(),
                            text(row.mediaType()),
                            row.binary()));
        }
        return normalized;
    }

    private static ResourceRef toStringRef(SkillMapper.VersionResourceRow row) {
        return new ResourceRef(
                row.path(),
                text(row.sha256()),
                row.sizeBytes(),
                text(row.mediaType()),
                row.binary());
    }

    /** 库侧的资源指纹：blob 的 sha256 与 {@link SkillManifests#contentHash} 同算法，可直接聚合。 */
    private static Map<String, String> hashByPath(List<ResourceRef> refs) {
        Map<String, String> hashes = new LinkedHashMap<>();
        refs.forEach(ref -> hashes.put(ref.path(), ref.sha256()));
        return hashes;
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

    private static long millis(LocalDateTime time) {
        return time == null ? 0L : time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /**
     * 定宽列归一化：{@code CHAR(64)} 的空串会被读成一串空格，而资源指纹参与缓存比较，
     * 空格串会让「无资源」被读成「资源变了」。哈希与文本列本身不可能带首尾空白，直接裁掉。
     */
    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static PayrollUnavailableException unavailable(String action, DataAccessException cause) {
        return new PayrollUnavailableException(action + "：" + cause.getMessage(), cause);
    }
}
