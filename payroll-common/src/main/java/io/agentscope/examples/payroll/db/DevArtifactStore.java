package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.DevArtifactInsert;
import io.agentscope.examples.payroll.db.mapper.DevArtifactMapper;
import io.agentscope.examples.payroll.db.mapper.DevArtifactMapper.ArtifactRow;
import io.agentscope.examples.payroll.devteam.DevArtifact;
import io.agentscope.examples.payroll.devteam.DevArtifactType;
import io.agentscope.examples.payroll.domain.PayrollException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 研发域产物库（P0-5）：按 {@code (task_id, artifact_type)} 递增版本，数据库是唯一事实源。
 *
 * <p>同内容重复提交直接返回最新版本，避免任务重投产生噪声版本；补丁类产物必须带
 * diff hash（未显式提供时取内容哈希）。产物超过上限直接拒绝，不做静默截断。
 */
public class DevArtifactStore {

    public static final int MAX_CONTENT_BYTES = 4 * 1024 * 1024;
    private static final int MAX_TASK_ID = 64;
    private static final int MAX_OWNER = 64;
    private static final int MAX_TITLE = 200;
    private static final int MAX_DIFF_HASH = 128;
    private static final Pattern TASK_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private final DevArtifactMapper mapper;

    public DevArtifactStore(DevArtifactMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 保存一份新版本；版本号现算与插入必须同事务，READ_COMMITTED 与迁移前
     * H2 默认隔离级别一致。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DevArtifact save(
            String taskId,
            DevArtifactType type,
            String owner,
            String title,
            String content,
            String diffHash) {
        String task = requireTaskId(taskId);
        if (type == null) {
            throw new PayrollException("产物类型不能为空");
        }
        String ownerValue = requireOwner(owner);
        String contentValue = content == null ? "" : content;
        long sizeBytes = contentValue.getBytes(StandardCharsets.UTF_8).length;
        if (sizeBytes > MAX_CONTENT_BYTES) {
            throw new PayrollException(
                    "产物超过 " + (MAX_CONTENT_BYTES / (1024 * 1024)) + "MB 上限：" + sizeBytes + " 字节");
        }
        String contentHash = sha256(contentValue);
        String titleValue = normalizeTitle(title, type);
        String diff = diffHash == null || diffHash.isBlank() ? contentHash : trimTo(diffHash, MAX_DIFF_HASH);
        String diffValue = type.patch() ? diff : null;

        Optional<DevArtifact> latest = latest(task, type);
        if (latest.isPresent()
                && latest.get().contentHash().equals(contentHash)
                && latest.get().title().equals(titleValue)
                && Objects.equals(latest.get().diffHash(), diffValue)) {
            return latest.get();
        }

        int version = mapper.nextVersion(task, type.id()) + 1;
        LocalDateTime now = LocalDateTime.now();
        DevArtifactInsert insert =
                new DevArtifactInsert(
                        task,
                        type.id(),
                        version,
                        ownerValue,
                        titleValue,
                        contentValue,
                        contentHash,
                        diffValue,
                        sizeBytes,
                        now);
        mapper.insert(insert);
        return find(task, type, version)
                .orElseGet(
                        () ->
                                new DevArtifact(
                                        insert.getArtifactId(),
                                        task,
                                        type.id(),
                                        version,
                                        ownerValue,
                                        titleValue,
                                        contentValue,
                                        contentHash,
                                        diffValue,
                                        sizeBytes,
                                        now));
    }

    /** 任务的全部产物，按写入顺序返回。 */
    public List<DevArtifact> list(String taskId) {
        String task = requireTaskId(taskId);
        return mapAll(mapper.list(task));
    }

    public List<DevArtifact> history(String taskId, DevArtifactType type) {
        String task = requireTaskId(taskId);
        requireType(type);
        return mapAll(mapper.history(task, type.id()));
    }

    public Optional<DevArtifact> latest(String taskId, DevArtifactType type) {
        String task = requireTaskId(taskId);
        requireType(type);
        return Optional.ofNullable(mapper.latest(task, type.id())).map(DevArtifactStore::map);
    }

    public Optional<DevArtifact> find(String taskId, DevArtifactType type, int version) {
        String task = requireTaskId(taskId);
        requireType(type);
        return Optional.ofNullable(mapper.find(task, type.id(), version))
                .map(DevArtifactStore::map);
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of()
                    .formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String requireTaskId(String taskId) {
        String value = taskId == null ? "" : taskId.trim();
        if (!TASK_ID.matcher(value).matches() || value.length() > MAX_TASK_ID) {
            throw new PayrollException("任务 ID 非法：仅允许字母、数字、点、下划线与短横线，最长 64 位");
        }
        return value;
    }

    private static String requireOwner(String owner) {
        String value = owner == null ? "" : owner.trim();
        if (value.isEmpty()) {
            throw new PayrollException("产物 owner 不能为空");
        }
        return trimTo(value, MAX_OWNER);
    }

    private static void requireType(DevArtifactType type) {
        if (type == null) {
            throw new PayrollException("产物类型不能为空");
        }
    }

    private static String normalizeTitle(String title, DevArtifactType type) {
        String value = title == null ? "" : title.trim();
        return value.isEmpty() ? type.fileName() : trimTo(value, MAX_TITLE);
    }

    private static String trimTo(String value, int max) {
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    private static List<DevArtifact> mapAll(List<ArtifactRow> rows) {
        List<DevArtifact> artifacts = new ArrayList<>(rows.size());
        for (ArtifactRow row : rows) {
            artifacts.add(map(row));
        }
        return List.copyOf(artifacts);
    }

    private static DevArtifact map(ArtifactRow row) {
        return new DevArtifact(
                row.artifactId(),
                row.taskId(),
                row.artifactType(),
                row.version(),
                row.owner(),
                row.title(),
                row.content(),
                row.contentHash(),
                row.diffHash(),
                row.sizeBytes(),
                row.createdAt());
    }
}
