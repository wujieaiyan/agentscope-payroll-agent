package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.AgentDefinitionMapper;
import io.agentscope.examples.payroll.db.mapper.AgentDefinitionMapper.DefinitionRow;
import io.agentscope.examples.payroll.db.mapper.AgentDefinitionMapper.RevisionRow;
import io.agentscope.examples.payroll.db.mapper.AgentDefinitionMapper.VersionInsert;
import io.agentscope.examples.payroll.db.mapper.AgentDefinitionMapper.VersionRow;
import io.agentscope.examples.payroll.domain.AgentDefinition;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import io.agentscope.examples.payroll.repository.AgentDefinitionRepository;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link AgentDefinitionRepository} 的 MyBatis 实现，H2 与 MySQL 共用同一套 SQL。
 *
 * <p>写路径在事务内 {@code SELECT ... FOR UPDATE} 锁住全部行后重算目录指纹，
 * 与前端回传的 revision 不一致即 409；行级 revision 每次更新递增。
 */
public class JdbcAgentDefinitionRepository implements AgentDefinitionRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcAgentDefinitionRepository.class);

    private final AgentDefinitionMapper mapper;

    public JdbcAgentDefinitionRepository(AgentDefinitionMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public Snapshot load() {
        try {
            Map<String, Long> revisions = new LinkedHashMap<>();
            List<AgentDefinition> items = new ArrayList<>();
            for (DefinitionRow row : mapper.loadAll()) {
                items.add(parse(row.id(), row.payloadJson()));
                revisions.put(row.id(), row.revision());
            }
            return new Snapshot(List.copyOf(items), revisionOf(revisions));
        } catch (DataAccessException e) {
            throw new PayrollUnavailableException("读取智能体定义失败：" + e.getMessage(), e);
        }
    }

    @Override
    public Optional<AgentDefinition> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        try {
            DefinitionRow row = mapper.find(id);
            return row == null
                    ? Optional.empty()
                    : Optional.of(parse(row.id(), row.payloadJson()));
        } catch (DataAccessException e) {
            throw new PayrollUnavailableException("读取智能体定义失败：" + e.getMessage(), e);
        }
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentDefinition save(
            AgentDefinition definition, String operator, String expectedRevision) {
        return save(definition, operator, expectedRevision, "");
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentDefinition save(
            AgentDefinition definition,
            String operator,
            String expectedRevision,
            String changeNote) {
        if (definition == null || definition.id() == null || definition.id().isBlank()) {
            throw new IllegalArgumentException("智能体定义缺少 id");
        }
        String payload = JsonSupport.toJson(definition);
        try {
            Map<String, Long> revisions = lockRevisions();
            requireRevision(revisionOf(revisions), expectedRevision);
            Long existing = revisions.get(definition.id());
            LocalDateTime now = LocalDateTime.now();
            if (existing == null) {
                mapper.insert(definition.id(), payload, 1, operator, now);
            } else {
                mapper.update(definition.id(), payload, existing + 1, operator, now);
            }
            appendVersion(definition.id(), payload, changeNote, operator, now);
            return definition;
        } catch (DataIntegrityViolationException e) {
            throw new PayrollConflictException(
                    "配置已被他人修改，请刷新后重试", currentRevisionQuietly());
        } catch (DataAccessException e) {
            throw new PayrollUnavailableException("保存智能体定义失败：" + e.getMessage(), e);
        }
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean delete(String id, String expectedRevision) {
        if (id == null || id.isBlank()) {
            return false;
        }
        try {
            Map<String, Long> revisions = lockRevisions();
            if (!revisions.containsKey(id)) {
                return false;
            }
            requireRevision(revisionOf(revisions), expectedRevision);
            mapper.deleteDefinition(id);
            // 历史只服务于仍然存在的智能体：删掉定义后保留版本行，重建同 id 时会串出旧历史。
            mapper.deleteVersions(id);
            return true;
        } catch (DataAccessException e) {
            throw new PayrollUnavailableException("删除智能体定义失败：" + e.getMessage(), e);
        }
    }

    @Override
    public List<Version> versions(String id) {
        if (id == null || id.isBlank()) {
            return List.of();
        }
        try {
            List<Version> versions = new ArrayList<>();
            boolean current = true;
            for (VersionRow row : mapper.versions(id)) {
                versions.add(
                        new Version(
                                row.versionNo(),
                                row.changeNote(),
                                row.createdBy(),
                                row.createdAt(),
                                current));
                current = false;
            }
            return List.copyOf(versions);
        } catch (DataAccessException e) {
            throw new PayrollUnavailableException("读取智能体版本历史失败：" + e.getMessage(), e);
        }
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentDefinition rollback(
            String id, int versionNo, String expectedRevision, String operator) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("智能体定义缺少 id");
        }
        if (versionNo <= 0) {
            throw new PayrollException("版本号必须大于 0");
        }
        try {
            Map<String, Long> revisions = lockRevisions();
            if (!revisions.containsKey(id)) {
                throw new PayrollException("智能体不存在：" + id);
            }
            requireRevision(revisionOf(revisions), expectedRevision);
            String payload = mapper.versionPayload(id, versionNo);
            if (payload == null) {
                throw new PayrollException("智能体 " + id + " 没有版本 v" + versionNo);
            }
            AgentDefinition restored = parse(id, payload);
            LocalDateTime now = LocalDateTime.now();
            mapper.update(id, payload, revisions.get(id) + 1, operator, now);
            appendVersion(id, payload, "回滚到 v" + versionNo, operator, now);
            return restored;
        } catch (DataIntegrityViolationException e) {
            throw new PayrollConflictException(
                    "配置已被他人修改，请刷新后重试", currentRevisionQuietly());
        } catch (DataAccessException e) {
            throw new PayrollUnavailableException("回滚智能体定义失败：" + e.getMessage(), e);
        }
    }

    /**
     * 追加一条版本行；version_no 取当前最大值 +1。写路径已锁住全部定义行，
     * 同一智能体的并发写在这里是串行的，不需要额外的序列。
     */
    private void appendVersion(
            String agentId,
            String payload,
            String changeNote,
            String operator,
            LocalDateTime now) {
        int versionNo = mapper.nextVersionNo(agentId);
        mapper.insertVersion(
                new VersionInsert(
                        agentId,
                        versionNo,
                        payload,
                        changeNote == null ? "" : changeNote,
                        operator,
                        now));
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int importIfEmpty(List<AgentDefinition> definitions, String operator) {
        if (definitions == null || definitions.isEmpty()) {
            return 0;
        }
        Map<String, AgentDefinition> byId = new LinkedHashMap<>();
        for (AgentDefinition definition : definitions) {
            if (definition != null && definition.id() != null && !definition.id().isBlank()) {
                byId.putIfAbsent(definition.id(), definition);
            }
        }
        List<AgentDefinition> distinct = new ArrayList<>(byId.values());
        String operatorValue = operator == null ? "" : operator;
        try {
            if (!lockRevisions().isEmpty()) {
                markRollbackOnly();
                return 0;
            }
            int imported = 0;
            LocalDateTime now = LocalDateTime.now();
            for (AgentDefinition definition : distinct) {
                String payload = JsonSupport.toJson(definition);
                mapper.insert(definition.id(), payload, 1, operatorValue, now);
                appendVersion(definition.id(), payload, "nacos-import", operatorValue, now);
                imported++;
            }
            return imported;
        } catch (DataIntegrityViolationException e) {
            log.info("[Agent] 另一节点已完成 Nacos 导入，本次跳过（{}）", e.getMessage());
            markRollbackOnly();
            return 0;
        } catch (DataAccessException e) {
            throw new PayrollUnavailableException("导入智能体定义失败：" + e.getMessage(), e);
        }
    }

    /** 锁住全部行后返回 id → 行级 revision；空表时由唯一键兜底并发插入。 */
    private Map<String, Long> lockRevisions() {
        Map<String, Long> revisions = new LinkedHashMap<>();
        for (RevisionRow row : mapper.lockAll()) {
            revisions.put(row.id(), row.revision());
        }
        return revisions;
    }

    /**
     * 已插入的部分定义必须随跳过一起撤销；无事务（未代理的直调）时只能保持现状，
     * 生产路径由 Spring 代理或 {@code DbMappers} 的事务代理保证处于事务内。
     */
    private static void markRollbackOnly() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
    }

    private static AgentDefinition parse(String id, String payload) {
        try {
            return JsonSupport.fromJson(payload, AgentDefinition.class);
        } catch (RuntimeException e) {
            throw new PayrollUnavailableException(
                    "解析智能体定义 " + id + " 失败：" + e.getMessage(), e);
        }
    }

    private static void requireRevision(String current, String expected) {
        if (expected == null || expected.isBlank()) {
            return;
        }
        if (!current.equals(expected)) {
            throw new PayrollConflictException("配置已被他人修改，请刷新后重试", current);
        }
    }

    /** 目录指纹：按 id 排序拼接行级 revision，任一行的写入都会改变整份指纹。 */
    private static String revisionOf(Map<String, Long> revisions) {
        StringBuilder raw = new StringBuilder();
        revisions.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> raw.append(entry.getKey()).append(':').append(entry.getValue()).append('\n'));
        return sha256(raw.toString());
    }

    private String currentRevisionQuietly() {
        try {
            return load().revision();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String sha256(String raw) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
