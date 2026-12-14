package io.agentscope.examples.payroll.prompt;

import io.agentscope.examples.payroll.db.mapper.PromptOverrideMapper;
import io.agentscope.examples.payroll.db.mapper.PromptOverrideMapper.DefinitionRow;
import io.agentscope.examples.payroll.db.mapper.PromptOverrideMapper.LockRow;
import io.agentscope.examples.payroll.db.mapper.PromptOverrideMapper.VersionInsert;
import io.agentscope.examples.payroll.db.mapper.PromptOverrideMapper.VersionRow;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link PromptOverrideStore} 的库实现：H2（MODE=MySQL）与 MySQL 共用 Mapper。
 *
 * <p>写路径与 {@code JdbcSkillStore} 同风格：先 {@code SELECT ... FOR UPDATE} 锁定义行，
 * 再分配版本号、递增 {@code revision}；过期 revision 抛 {@link PayrollConflictException}（409）。
 * 首次保存才记录 {@code baseline_hash}，之后不覆盖——它是漂移检测的锚点。
 */
public class JdbcPromptOverrideStore implements PromptOverrideStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcPromptOverrideStore.class);

    private static final int MAX_CHANGE_NOTE_CHARS = 200;

    private final PromptOverrideMapper mapper;

    public JdbcPromptOverrideStore(PromptOverrideMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<Definition> definitions() {
        try {
            List<Definition> result = new ArrayList<>();
            for (DefinitionRow row : mapper.definitions()) {
                result.add(readDefinition(row));
            }
            return result;
        } catch (DataAccessException e) {
            throw unavailable("读取提示词目录失败", e);
        }
    }

    @Override
    public Optional<Definition> definition(String key) {
        try {
            return Optional.ofNullable(mapper.definition(key)).map(JdbcPromptOverrideStore::readDefinition);
        } catch (DataAccessException e) {
            throw unavailable("读取提示词定义失败", e);
        }
    }

    @Override
    public List<Version> versions(String key) {
        try {
            List<Version> result = new ArrayList<>();
            for (VersionRow row : mapper.versions(key)) {
                result.add(
                        new Version(
                                row.versionNo(),
                                row.versionId(),
                                row.bodyMd(),
                                text(row.contentHash()),
                                row.contentLength(),
                                row.changeNote(),
                                row.createdBy(),
                                row.createdAt(),
                                row.current()));
            }
            return result;
        } catch (DataAccessException e) {
            throw unavailable("读取提示词版本失败", e);
        }
    }

    @Override
    public Optional<String> currentBody(String key) {
        try {
            return Optional.ofNullable(mapper.currentBody(key));
        } catch (DataAccessException e) {
            throw unavailable("读取提示词覆盖正文失败", e);
        }
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Definition save(
            String key,
            String baselinePath,
            String baselineHash,
            String bodyMd,
            String changeNote,
            String actor,
            String expectedRevision) {
        if (bodyMd == null || bodyMd.isBlank()) {
            throw new PayrollException("提示词正文不能为空");
        }
        String note = changeNote == null ? "" : changeNote.trim();
        if (note.length() > MAX_CHANGE_NOTE_CHARS) {
            throw new PayrollException("变更说明不能超过 " + MAX_CHANGE_NOTE_CHARS + " 字");
        }
        String contentHash = PromptHashes.sha256Hex(bodyMd);
        try {
            LockRow locked = mapper.lock(key);
            if (locked == null) {
                mapper.insertDefinition(
                        key, baselinePath, baselineHash == null ? "" : baselineHash, actor);
            } else {
                requireRevision(locked.revision(), expectedRevision);
            }
            int versionNo = mapper.nextVersionNo(key);
            VersionInsert insert =
                    new VersionInsert(
                            key,
                            versionNo,
                            bodyMd,
                            contentHash,
                            bodyMd.length(),
                            note,
                            actor);
            mapper.insertVersion(insert);
            if (insert.versionId() <= 0) {
                throw new PayrollException(
                        "提示词版本写入后未取到 version_id：" + key + " v" + versionNo);
            }
            mapper.updatePointer(key, insert.versionId(), actor);
            log.info("[Prompt] 保存覆盖 {} v{}（{} 字）", key, versionNo, bodyMd.length());
        } catch (DataIntegrityViolationException e) {
            throw new PayrollException("提示词版本号冲突，请重试：" + key, e);
        } catch (DataAccessException e) {
            throw unavailable("保存提示词 " + key + " 失败", e);
        }
        return definition(key).orElseThrow(() -> new PayrollException("保存后读不到提示词定义：" + key));
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Definition rollback(String key, int versionNo, String actor, String expectedRevision) {
        try {
            LockRow locked = mapper.lock(key);
            if (locked == null) {
                throw new PayrollException("提示词覆盖不存在：" + key);
            }
            requireRevision(locked.revision(), expectedRevision);
            Long versionId = mapper.versionId(key, versionNo);
            if (versionId == null) {
                throw new PayrollException("版本不存在：v" + versionNo);
            }
            if (versionId.equals(locked.currentVersionId())) {
                throw new PayrollException("v" + versionNo + " 已是当前版本，无需回滚");
            }
            mapper.updatePointer(key, versionId, actor);
            log.info("[Prompt] 回滚覆盖 {} 到 v{}", key, versionNo);
        } catch (DataAccessException e) {
            throw unavailable("回滚提示词 " + key + " 失败", e);
        }
        return definition(key).orElseThrow(() -> new PayrollException("回滚后读不到提示词定义：" + key));
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean clear(String key, String expectedRevision) {
        try {
            LockRow locked = mapper.lock(key);
            if (locked == null) {
                return false;
            }
            requireRevision(locked.revision(), expectedRevision);
            mapper.deleteVersions(key);
            mapper.deleteDefinition(key);
            log.info("[Prompt] 已清除覆盖 {}", key);
            return true;
        } catch (DataAccessException e) {
            throw unavailable("清除提示词覆盖 " + key + " 失败", e);
        }
    }

    @Override
    public String fingerprint() {
        StringBuilder canonical = new StringBuilder();
        try {
            for (PromptOverrideMapper.FingerprintRow row : mapper.fingerprintRows()) {
                canonical
                        .append(row.promptKey())
                        .append(':')
                        .append(row.currentVersionId())
                        .append('\n');
            }
        } catch (DataAccessException e) {
            throw unavailable("读取提示词目录指纹失败", e);
        }
        return PromptHashes.sha256Hex(canonical.toString());
    }

    private static void requireRevision(long actual, String expected) {
        if (expected == null || expected.isBlank()) {
            return;
        }
        if (!String.valueOf(actual).equals(expected.trim())) {
            throw new PayrollConflictException("配置已被他人修改，请刷新后重试", String.valueOf(actual));
        }
    }

    private static Definition readDefinition(DefinitionRow row) {
        return new Definition(
                row.promptKey(),
                row.baselinePath(),
                text(row.baselineHash()),
                row.currentVersionId(),
                row.currentVersionNo() == null ? 0 : row.currentVersionNo(),
                row.revision(),
                row.createdBy(),
                row.createdAt(),
                row.updatedBy(),
                row.updatedAt());
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static PayrollUnavailableException unavailable(String action, DataAccessException cause) {
        return new PayrollUnavailableException(action + "：" + cause.getMessage(), cause);
    }
}
