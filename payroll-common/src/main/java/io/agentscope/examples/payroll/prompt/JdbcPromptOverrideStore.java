package io.agentscope.examples.payroll.prompt;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link PromptOverrideStore} 的库实现：H2（MODE=MySQL）与 MySQL 共用语句。
 *
 * <p>写路径与 {@code JdbcSkillStore} 同风格：先 {@code SELECT ... FOR UPDATE} 锁定义行，
 * 再分配版本号、递增 {@code revision}；过期 revision 抛 {@link PayrollConflictException}（409）。
 * 首次保存才记录 {@code baseline_hash}，之后不覆盖——它是漂移检测的锚点。
 */
public final class JdbcPromptOverrideStore implements PromptOverrideStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcPromptOverrideStore.class);

    private static final int MAX_CHANGE_NOTE_CHARS = 200;

    private static final String SELECT_DEFINITION =
            """
            SELECT d.prompt_key, d.baseline_path, d.baseline_hash, d.current_version_id,
                   d.revision, d.created_by, d.created_at, d.updated_by, d.updated_at,
                   v.version_no
            FROM prompt_definition d
            LEFT JOIN prompt_version v ON v.version_id = d.current_version_id
            """;

    private static final String SELECT_DEFINITIONS =
            SELECT_DEFINITION + " ORDER BY d.prompt_key ASC";

    private static final String SELECT_DEFINITION_BY_KEY =
            SELECT_DEFINITION + " WHERE d.prompt_key = ?";

    private static final String SELECT_DEFINITION_FOR_UPDATE =
            "SELECT prompt_key, revision, current_version_id FROM prompt_definition WHERE prompt_key = ? FOR UPDATE";

    private static final String SELECT_VERSIONS =
            """
            SELECT v.version_no, v.version_id, v.body_md, v.content_hash, v.content_length,
                   v.change_note, v.created_by, v.created_at,
                   CASE WHEN v.version_id = d.current_version_id THEN 1 ELSE 0 END AS current_flag
            FROM prompt_version v
            JOIN prompt_definition d ON d.prompt_key = v.prompt_key
            WHERE v.prompt_key = ?
            ORDER BY v.version_no DESC
            """;

    private static final String SELECT_CURRENT_BODY =
            """
            SELECT v.body_md
            FROM prompt_definition d
            JOIN prompt_version v ON v.version_id = d.current_version_id
            WHERE d.prompt_key = ?
            """;

    private static final String SELECT_VERSION_ID =
            "SELECT version_id FROM prompt_version WHERE prompt_key = ? AND version_no = ?";

    private static final String SELECT_NEXT_VERSION_NO =
            "SELECT COALESCE(MAX(version_no), 0) + 1 FROM prompt_version WHERE prompt_key = ?";

    private static final String SELECT_FINGERPRINT =
            "SELECT prompt_key, current_version_id FROM prompt_definition ORDER BY prompt_key ASC";

    private static final String INSERT_DEFINITION =
            """
            INSERT INTO prompt_definition
                (prompt_key, baseline_path, baseline_hash, current_version_id, revision,
                 created_by, updated_by)
            VALUES (?, ?, ?, NULL, 0, ?, ?)
            """;

    private static final String INSERT_VERSION =
            """
            INSERT INTO prompt_version
                (prompt_key, version_no, body_md, content_hash, content_length, change_note, created_by)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String UPDATE_POINTER =
            """
            UPDATE prompt_definition
            SET current_version_id = ?, revision = revision + 1, updated_by = ?
            WHERE prompt_key = ?
            """;

    private static final String DELETE_VERSIONS = "DELETE FROM prompt_version WHERE prompt_key = ?";

    private static final String DELETE_DEFINITION = "DELETE FROM prompt_definition WHERE prompt_key = ?";

    private final PayrollDatabase database;

    public JdbcPromptOverrideStore(PayrollDatabase database) {
        this.database = database;
    }

    @Override
    public List<Definition> definitions() {
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(SELECT_DEFINITIONS);
                ResultSet rs = statement.executeQuery()) {
            List<Definition> result = new ArrayList<>();
            while (rs.next()) {
                result.add(readDefinition(rs));
            }
            return result;
        } catch (SQLException e) {
            throw unavailable("读取提示词目录失败", e);
        }
    }

    @Override
    public Optional<Definition> definition(String key) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(SELECT_DEFINITION_BY_KEY)) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(readDefinition(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw unavailable("读取提示词定义失败", e);
        }
    }

    @Override
    public List<Version> versions(String key) {
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(SELECT_VERSIONS)) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                List<Version> result = new ArrayList<>();
                while (rs.next()) {
                    result.add(
                            new Version(
                                    rs.getInt("version_no"),
                                    rs.getLong("version_id"),
                                    rs.getString("body_md"),
                                    text(rs.getString("content_hash")),
                                    rs.getInt("content_length"),
                                    rs.getString("change_note"),
                                    rs.getString("created_by"),
                                    timestamp(rs.getTimestamp("created_at")),
                                    rs.getInt("current_flag") == 1));
                }
                return result;
            }
        } catch (SQLException e) {
            throw unavailable("读取提示词版本失败", e);
        }
    }

    @Override
    public Optional<String> currentBody(String key) {
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(SELECT_CURRENT_BODY)) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw unavailable("读取提示词覆盖正文失败", e);
        }
    }

    @Override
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
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            boolean committed = false;
            try {
                Locked locked = lock(connection, key);
                if (locked == null) {
                    insert(connection, key, baselinePath, baselineHash, actor);
                } else {
                    requireRevision(locked.revision(), expectedRevision);
                }
                int versionNo = nextVersionNo(connection, key);
                long versionId =
                        insertVersion(connection, key, versionNo, bodyMd, contentHash, note, actor);
                updatePointer(connection, key, versionId, actor);
                connection.commit();
                committed = true;
                log.info("[Prompt] 保存覆盖 {} v{}（{} 字）", key, versionNo, bodyMd.length());
            } catch (SQLException e) {
                rollback(connection, e);
                if (integrityViolation(e)) {
                    throw new PayrollException("提示词版本号冲突，请重试：" + key, e);
                }
                throw unavailable("保存提示词 " + key + " 失败", e);
            } catch (RuntimeException e) {
                rollback(connection, e);
                throw e;
            } finally {
                if (!committed) {
                    connection.setAutoCommit(true);
                }
            }
        } catch (SQLException e) {
            throw unavailable("连接数据库失败", e);
        }
        return definition(key).orElseThrow(() -> new PayrollException("保存后读不到提示词定义：" + key));
    }

    @Override
    public Definition rollback(String key, int versionNo, String actor, String expectedRevision) {
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            boolean committed = false;
            try {
                Locked locked = lock(connection, key);
                if (locked == null) {
                    throw new PayrollException("提示词覆盖不存在：" + key);
                }
                requireRevision(locked.revision(), expectedRevision);
                Long versionId = versionId(connection, key, versionNo);
                if (versionId == null) {
                    throw new PayrollException("版本不存在：v" + versionNo);
                }
                if (versionId.equals(locked.currentVersionId())) {
                    throw new PayrollException("v" + versionNo + " 已是当前版本，无需回滚");
                }
                updatePointer(connection, key, versionId, actor);
                connection.commit();
                committed = true;
                log.info("[Prompt] 回滚覆盖 {} 到 v{}", key, versionNo);
            } catch (SQLException e) {
                rollback(connection, e);
                throw unavailable("回滚提示词 " + key + " 失败", e);
            } catch (RuntimeException e) {
                rollback(connection, e);
                throw e;
            } finally {
                if (!committed) {
                    connection.setAutoCommit(true);
                }
            }
        } catch (SQLException e) {
            throw unavailable("连接数据库失败", e);
        }
        return definition(key).orElseThrow(() -> new PayrollException("回滚后读不到提示词定义：" + key));
    }

    @Override
    public boolean clear(String key, String expectedRevision) {
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            boolean committed = false;
            try {
                Locked locked = lock(connection, key);
                if (locked == null) {
                    return false;
                }
                requireRevision(locked.revision(), expectedRevision);
                update(connection, DELETE_VERSIONS, key);
                update(connection, DELETE_DEFINITION, key);
                connection.commit();
                committed = true;
                log.info("[Prompt] 已清除覆盖 {}", key);
                return true;
            } catch (SQLException e) {
                rollback(connection, e);
                throw unavailable("清除提示词覆盖 " + key + " 失败", e);
            } catch (RuntimeException e) {
                rollback(connection, e);
                throw e;
            } finally {
                if (!committed) {
                    connection.setAutoCommit(true);
                }
            }
        } catch (SQLException e) {
            throw unavailable("连接数据库失败", e);
        }
    }

    @Override
    public String fingerprint() {
        StringBuilder canonical = new StringBuilder();
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(SELECT_FINGERPRINT);
                ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                canonical
                        .append(rs.getString("prompt_key"))
                        .append(':')
                        .append(rs.getObject("current_version_id"))
                        .append('\n');
            }
        } catch (SQLException e) {
            throw unavailable("读取提示词目录指纹失败", e);
        }
        return PromptHashes.sha256Hex(canonical.toString());
    }

    private record Locked(long revision, Long currentVersionId) {}

    private static Locked lock(Connection connection, String key) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(SELECT_DEFINITION_FOR_UPDATE)) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Locked(rs.getLong("revision"), (Long) rs.getObject("current_version_id"));
            }
        }
    }

    private static void insert(
            Connection connection,
            String key,
            String baselinePath,
            String baselineHash,
            String actor)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_DEFINITION)) {
            statement.setString(1, key);
            statement.setString(2, baselinePath);
            statement.setString(3, baselineHash == null ? "" : baselineHash);
            statement.setString(4, actor);
            statement.setString(5, actor);
            statement.executeUpdate();
        }
    }

    private static int nextVersionNo(Connection connection, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_NEXT_VERSION_NO)) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 1;
            }
        }
    }

    private static long insertVersion(
            Connection connection,
            String key,
            int versionNo,
            String bodyMd,
            String contentHash,
            String changeNote,
            String actor)
            throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(INSERT_VERSION, Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, key);
            statement.setInt(2, versionNo);
            statement.setString(3, bodyMd);
            statement.setString(4, contentHash);
            statement.setInt(5, bodyMd.length());
            statement.setString(6, changeNote);
            statement.setString(7, actor);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
        }
        throw new PayrollException("提示词版本写入后未取到 version_id：" + key + " v" + versionNo);
    }

    private static Long versionId(Connection connection, String key, int versionNo)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_VERSION_ID)) {
            statement.setString(1, key);
            statement.setInt(2, versionNo);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static void updatePointer(Connection connection, String key, long versionId, String actor)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_POINTER)) {
            statement.setLong(1, versionId);
            statement.setString(2, actor);
            statement.setString(3, key);
            statement.executeUpdate();
        }
    }

    private static void update(Connection connection, String sql, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            statement.executeUpdate();
        }
    }

    private static void requireRevision(long actual, String expected) {
        if (expected == null || expected.isBlank()) {
            return;
        }
        if (!String.valueOf(actual).equals(expected.trim())) {
            throw new PayrollConflictException("配置已被他人修改，请刷新后重试", String.valueOf(actual));
        }
    }

    private static Definition readDefinition(ResultSet rs) throws SQLException {
        return new Definition(
                rs.getString("prompt_key"),
                rs.getString("baseline_path"),
                text(rs.getString("baseline_hash")),
                (Long) rs.getObject("current_version_id"),
                rs.getInt("version_no"),
                rs.getLong("revision"),
                rs.getString("created_by"),
                timestamp(rs.getTimestamp("created_at")),
                rs.getString("updated_by"),
                timestamp(rs.getTimestamp("updated_at")));
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static java.time.LocalDateTime timestamp(Timestamp value) {
        return value == null ? null : value.toLocalDateTime();
    }

    private static boolean integrityViolation(SQLException e) {
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }

    private static PayrollUnavailableException unavailable(String action, SQLException cause) {
        return new PayrollUnavailableException(action + "：" + cause.getMessage(), cause);
    }

    private static void rollback(Connection connection, Exception cause) {
        try {
            connection.rollback();
        } catch (SQLException rollback) {
            cause.addSuppressed(rollback);
        }
    }
}
