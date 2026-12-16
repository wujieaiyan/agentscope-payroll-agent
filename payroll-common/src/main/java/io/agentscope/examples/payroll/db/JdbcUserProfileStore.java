package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.UserProfileMapper;
import io.agentscope.examples.payroll.db.mapper.UserProfileMapper.ExtractionRow;
import io.agentscope.examples.payroll.db.mapper.UserProfileMapper.ExtractionStateRow;
import io.agentscope.examples.payroll.db.mapper.UserProfileMapper.ItemInsert;
import io.agentscope.examples.payroll.db.mapper.UserProfileMapper.ItemRow;
import io.agentscope.examples.payroll.db.mapper.UserProfileMapper.RevisionRow;
import io.agentscope.examples.payroll.profile.UserProfileExtraction;
import io.agentscope.examples.payroll.profile.UserProfileItem;
import io.agentscope.examples.payroll.profile.UserProfileStore;
import io.agentscope.examples.payroll.profile.UserProfileTaxonomy;
import io.agentscope.examples.payroll.profile.UserProfileTurn;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 用户工作偏好的读写：条目 CRUD 与认领式抽取凭证；SQL 在 {@link UserProfileMapper}。 */
public class JdbcUserProfileStore implements UserProfileStore {

    private static final Duration LEASE = Duration.ofMinutes(10);
    private static final Duration COOLDOWN = Duration.ofHours(1);
    private static final int MAX_ATTEMPTS = 3;

    private final UserProfileMapper mapper;

    public JdbcUserProfileStore(UserProfileMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<UserProfileItem> items(long userId, boolean includeInactive) {
        return call(
                "查询工作偏好失败：",
                () ->
                        mapper.items(userId, includeInactive).stream()
                                .map(JdbcUserProfileStore::toItem)
                                .toList());
    }

    @Override
    public List<UserProfileItem> active(long userId, int limit) {
        return call(
                "查询工作偏好失败：",
                () ->
                        mapper.active(userId, Math.max(1, limit)).stream()
                                .map(JdbcUserProfileStore::toItem)
                                .toList());
    }

    @Override
    public Optional<String> revision(long userId) {
        RevisionRow row = call("读取工作偏好指纹失败：", () -> mapper.revision(userId));
        if (row == null || row.total() == 0) {
            return Optional.empty();
        }
        long epoch = row.lastAt() == null ? 0L : row.lastAt().toEpochSecond(ZoneOffset.UTC);
        return Optional.of(sha256(userId + "|" + epoch + "|" + row.total()));
    }

    @Override
    public Optional<UserProfileItem> item(long itemId, long userId) {
        return call(
                "查询工作偏好失败：",
                () -> Optional.ofNullable(mapper.item(itemId, userId)).map(JdbcUserProfileStore::toItem));
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UserProfileItem upsert(UserProfileItem item) {
        LocalDateTime now = LocalDateTime.now();
        try {
            long id = upsertInternal(item, now);
            ItemRow row = mapper.item(id, item.userId());
            if (row == null) {
                throw new IllegalStateException("偏好条目写入后不可见：" + id);
            }
            return toItem(row);
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存工作偏好失败：" + e.getMessage(), e);
        }
    }

    @Override
    public boolean updateStatus(long itemId, long userId, String status) {
        return call(
                "更新工作偏好状态失败：",
                () -> mapper.updateStatus(itemId, userId, status, LocalDateTime.now()) > 0);
    }

    @Override
    public boolean delete(long itemId, long userId) {
        return call("删除工作偏好失败：", () -> mapper.delete(itemId, userId) > 0);
    }

    @Override
    public int deleteAll(long userId) {
        return call("清空工作偏好失败：", () -> mapper.deleteAll(userId));
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int purge(long userId) {
        return call(
                "合规删除工作偏好失败：",
                () -> mapper.deleteAll(userId) + mapper.deleteExtractions(userId));
    }

    @Override
    public int touchInjected(long userId, List<Long> itemIds, LocalDateTime now) {
        if (itemIds == null || itemIds.isEmpty()) {
            return 0;
        }
        return call("累计偏好注入次数失败：", () -> mapper.touchInjected(userId, itemIds, now));
    }

    @Override
    public List<String> departments() {
        return call("读取偏好词典失败：", mapper::departmentNames);
    }

    @Override
    public List<String> cities() {
        return call("读取偏好词典失败：", mapper::cities);
    }

    @Override
    public List<UserProfileTurn> window(long userId, int maxTurns) {
        UserProfileMapper.CursorRow cursor = call("读取偏好抽取游标失败：", () -> mapper.cursor(userId));
        return call(
                "读取偏好抽取窗口失败：",
                () ->
                        mapper.window(
                                        userId,
                                        cursor == null ? null : cursor.startedAt(),
                                        cursor == null ? null : cursor.turnId(),
                                        Math.max(1, maxTurns))
                                .stream()
                                .map(
                                        row ->
                                                new UserProfileTurn(
                                                        row.turnId(),
                                                        row.userId(),
                                                        row.startedAt(),
                                                        row.content()))
                                .toList());
    }

    @Override
    public Claim claim(long userId, String targetTurnId, LocalDateTime now) {
        try {
            mapper.insertExtraction(userId, targetTurnId, now);
            return Claim.CLAIMED;
        } catch (DuplicateKeyException e) {
            return reclaim(userId, targetTurnId, now);
        } catch (DataAccessException e) {
            throw new IllegalStateException("认领偏好抽取失败：" + e.getMessage(), e);
        }
    }

    private Claim reclaim(long userId, String targetTurnId, LocalDateTime now) {
        ExtractionStateRow row =
                call(
                        "检查偏好抽取凭证失败：",
                        () -> mapper.extractionState(userId, targetTurnId));
        if (row == null) {
            return Claim.DUPLICATE;
        }
        String status = row.status();
        int attempts = row.attempts();
        LocalDateTime updatedAt = row.updatedAt();
        if (UserProfileExtraction.STATUS_CLAIMED.equals(status)) {
            if (!updatedAt.isBefore(now.minus(LEASE))) {
                return Claim.DUPLICATE;
            }
            return call(
                            "接管偏好抽取失败：",
                            () ->
                                    mapper.takeoverClaimed(
                                            userId, targetTurnId, now, now.minus(LEASE)))
                            > 0
                    ? Claim.CLAIMED
                    : Claim.DUPLICATE;
        }
        if (UserProfileExtraction.STATUS_FAILED.equals(status)) {
            if (attempts >= MAX_ATTEMPTS) {
                call("跳过偏好抽取失败：", () -> mapper.skipFailed(userId, targetTurnId, now));
                return Claim.DUPLICATE;
            }
            if (!updatedAt.isBefore(now.minus(COOLDOWN))) {
                return Claim.COOLDOWN;
            }
            return call(
                            "接管偏好抽取失败：",
                            () ->
                                    mapper.takeoverFailed(
                                            userId, targetTurnId, now, now.minus(COOLDOWN)))
                            > 0
                    ? Claim.CLAIMED
                    : Claim.DUPLICATE;
        }
        return Claim.DUPLICATE;
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void complete(
            long userId, String targetTurnId, List<UserProfileItem> items, LocalDateTime now) {
        try {
            List<String> departments = mapper.allDepartmentNames();
            List<String> cities = mapper.cities();
            for (UserProfileItem item : items) {
                if (item == null) {
                    continue;
                }
                String source = item.source();
                if (!UserProfileItem.SOURCE_RULE.equals(source)
                        && !UserProfileItem.SOURCE_MODEL.equals(source)) {
                    continue;
                }
                Optional<String> canonical =
                        UserProfileTaxonomy.canonicalValue(
                                item.category(), item.itemKey(), item.itemValue(), departments, cities);
                if (canonical.isEmpty()) {
                    continue;
                }
                UserProfileItem candidate =
                        new UserProfileItem(
                                0L,
                                userId,
                                UserProfileTaxonomy.normalizeCategory(item.category()),
                                UserProfileTaxonomy.normalizeKey(item.itemKey()),
                                canonical.get(),
                                Math.max(0.0, Math.min(1.0, item.confidence())),
                                source,
                                item.sourceTurnId(),
                                truncate(item.evidence(), 200),
                                item.status(),
                                0,
                                null,
                                now,
                                now);
                upsertInternal(candidate, now);
            }
            mapper.markDone(userId, targetTurnId, now);
        } catch (DataAccessException e) {
            throw new IllegalStateException("写入工作偏好失败：" + e.getMessage(), e);
        }
    }

    @Override
    public boolean fail(long userId, String targetTurnId, String detail, LocalDateTime now) {
        call(
                "记录偏好抽取失败状态失败：",
                () ->
                        mapper.markFailed(
                                userId,
                                targetTurnId,
                                MAX_ATTEMPTS,
                                truncate(detail, 200),
                                now));
        return extraction(userId, targetTurnId)
                .map(row -> UserProfileExtraction.STATUS_SKIPPED.equals(row.status()))
                .orElse(false);
    }

    @Override
    public Optional<UserProfileExtraction> extraction(long userId, String targetTurnId) {
        return call(
                "查询偏好抽取凭证失败：",
                () ->
                        Optional.ofNullable(mapper.extraction(userId, targetTurnId))
                                .map(JdbcUserProfileStore::toExtraction));
    }

    @Override
    public int cleanup(LocalDateTime before) {
        return call("清理偏好抽取凭证失败：", () -> mapper.cleanup(before));
    }

    private long upsertInternal(UserProfileItem item, LocalDateTime now) {
        String category = UserProfileTaxonomy.normalizeCategory(item.category());
        String key = UserProfileTaxonomy.normalizeKey(item.itemKey());
        Long existing = mapper.findIdByKey(item.userId(), category, key);
        if (existing == null) {
            ItemInsert insert =
                    new ItemInsert(
                            item.userId(),
                            category,
                            key,
                            item.itemValue(),
                            item.confidence(),
                            item.source(),
                            item.sourceTurnId(),
                            item.evidence(),
                            item.status(),
                            now,
                            now);
            try {
                mapper.insertItem(insert);
                return insert.getItemId();
            } catch (DuplicateKeyException e) {
                // 并发插入同一键：退化为更新，最后写入者生效。
                return updateInternal(item.userId(), category, key, item, now);
            }
        }
        return updateInternal(item.userId(), category, key, item, now);
    }

    private long updateInternal(
            long userId, String category, String key, UserProfileItem item, LocalDateTime now) {
        boolean manual = UserProfileItem.SOURCE_MANUAL.equals(item.source());
        mapper.updateItem(
                userId,
                category,
                key,
                item.itemValue(),
                item.confidence(),
                item.source(),
                item.sourceTurnId(),
                item.evidence(),
                item.status(),
                manual,
                now);
        Long id = mapper.findIdByKey(userId, category, key);
        return id == null ? 0L : id;
    }

    private static <T> T call(String message, Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException e) {
            throw new IllegalStateException(message + e.getMessage(), e);
        }
    }

    private static UserProfileItem toItem(ItemRow row) {
        return new UserProfileItem(
                row.itemId(),
                row.userId(),
                row.category(),
                row.itemKey(),
                row.itemValue(),
                row.confidence(),
                row.source(),
                row.sourceTurnId(),
                row.evidence(),
                row.status(),
                row.injectedCount(),
                row.lastInjectedAt(),
                row.createdAt(),
                row.updatedAt());
    }

    private static UserProfileExtraction toExtraction(ExtractionRow row) {
        return new UserProfileExtraction(
                row.extractionId(),
                row.userId(),
                row.targetTurnId(),
                row.status(),
                row.attempts(),
                row.detail(),
                row.createdAt(),
                row.updatedAt());
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String sha256(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of()
                    .formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 24);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
