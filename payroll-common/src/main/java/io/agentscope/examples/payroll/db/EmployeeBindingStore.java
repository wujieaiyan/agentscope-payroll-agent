package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 账号与员工档案的显式绑定；一账号一条、一员工一个账号，写路径按 revision 做乐观并发。 */
public final class EmployeeBindingStore {

    private static final int MAX_QUERY_ROWS = 200;

    private static final String VIEW_SELECT =
            """
            SELECT u.user_id, u.username, u.display_name, u.active,
                   b.employee_id, b.revision, e.name AS employee_name, e.department
            FROM app_users u
            LEFT JOIN account_employee_binding b ON b.user_id = u.user_id
            LEFT JOIN employees e ON e.employee_id = b.employee_id
            """;

    private final PayrollDatabase database;

    public EmployeeBindingStore(PayrollDatabase database) {
        this.database = database;
    }

    public record Binding(
            long userId,
            String employeeId,
            String source,
            long revision,
            Long boundBy,
            LocalDateTime boundAt,
            LocalDateTime updatedAt) {}

    public record BindingView(
            long userId,
            String username,
            String displayName,
            String employeeId,
            String employeeName,
            String employeeDepartment,
            long revision,
            String bindingStatus,
            boolean active) {}

    public Optional<Binding> find(long userId) {
        String sql =
                """
                SELECT user_id, employee_id, source, revision, bound_by, bound_at, updated_at
                FROM account_employee_binding WHERE user_id = ?
                """;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(mapBinding(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询身份绑定失败：" + e.getMessage(), e);
        }
    }

    /** 单账号的完整视图（账号 + 员工姓名/部门），用于组装身份快照。 */
    public Optional<BindingView> view(long userId) {
        String sql = VIEW_SELECT + " WHERE u.user_id = ?";
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(mapView(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询身份绑定失败：" + e.getMessage(), e);
        }
    }

    /** 管理台列表：账号为主，左连绑定与员工档案；query 同时匹配账号、显示名、工号与员工姓名。 */
    public List<BindingView> search(String query) {
        String keyword = query == null ? "" : query.trim();
        String sql =
                keyword.isEmpty()
                        ? VIEW_SELECT + " ORDER BY u.user_id LIMIT " + MAX_QUERY_ROWS
                        : VIEW_SELECT
                                + """
                                 WHERE LOWER(u.username) LIKE ?
                                    OR LOWER(u.display_name) LIKE ?
                                    OR LOWER(COALESCE(b.employee_id, '')) LIKE ?
                                    OR LOWER(COALESCE(e.name, '')) LIKE ?
                                 ORDER BY u.user_id LIMIT """
                                + " "
                                + MAX_QUERY_ROWS;
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            if (!keyword.isEmpty()) {
                String pattern = "%" + keyword.toLowerCase() + "%";
                for (int i = 1; i <= 4; i++) {
                    statement.setString(i, pattern);
                }
            }
            try (ResultSet rs = statement.executeQuery()) {
                List<BindingView> rows = new ArrayList<>();
                while (rs.next()) {
                    rows.add(mapView(rs));
                }
                return List.copyOf(rows);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询身份绑定失败：" + e.getMessage(), e);
        }
    }

    /**
     * 建立或变更绑定：员工必须存在且未被其它账号占用；revision 为 null 表示新建或管理员已知当前值。
     *
     * @return 写入后的绑定
     */
    public Binding upsert(long actorUserId, long userId, String employeeId, Long expectedRevision) {
        String normalized = requireText(employeeId, "工号").toUpperCase();
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                requireUser(connection, userId);
                requireEmployee(connection, normalized);
                Binding existing = findInTx(connection, userId).orElse(null);
                if (existing == null) {
                    Long owner = findOwner(connection, normalized);
                    if (owner != null) {
                        throw conflict("该员工已被账号 " + owner + " 绑定", "0");
                    }
                    insert(connection, actorUserId, userId, normalized);
                    connection.commit();
                    return findAfterCommit(userId);
                }
                if (expectedRevision != null && expectedRevision != existing.revision()) {
                    throw conflict(
                            "绑定已被其他管理员修改，请刷新后重试",
                            Long.toString(existing.revision()));
                }
                Long owner = findOwner(connection, normalized);
                if (owner != null && owner != userId) {
                    throw conflict("该员工已被账号 " + owner + " 绑定", Long.toString(existing.revision()));
                }
                update(connection, actorUserId, userId, normalized, existing.revision());
                connection.commit();
                return findAfterCommit(userId);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("保存身份绑定失败：" + e.getMessage(), e);
        }
    }

    /** 解除绑定；不存在时返回空，revision 不匹配返回 409。 */
    public Optional<Binding> revoke(long userId, Long expectedRevision) {
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                Binding existing = findInTx(connection, userId).orElse(null);
                if (existing == null) {
                    connection.rollback();
                    return Optional.empty();
                }
                if (expectedRevision != null && expectedRevision != existing.revision()) {
                    throw conflict(
                            "绑定已被其他管理员修改，请刷新后重试",
                            Long.toString(existing.revision()));
                }
                try (PreparedStatement statement =
                        connection.prepareStatement(
                                "DELETE FROM account_employee_binding WHERE user_id = ?")) {
                    statement.setLong(1, userId);
                    statement.executeUpdate();
                }
                connection.commit();
                return Optional.of(existing);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("解除身份绑定失败：" + e.getMessage(), e);
        }
    }

    private Binding findAfterCommit(long userId) {
        return find(userId).orElseThrow(() -> new IllegalStateException("绑定写入后读取失败"));
    }

    private static void requireUser(Connection connection, long userId) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("SELECT 1 FROM app_users WHERE user_id = ?")) {
            statement.setLong(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    throw new PayrollNotFoundException("账号不存在：" + userId);
                }
            }
        }
    }

    private static void requireEmployee(Connection connection, String employeeId)
            throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT 1 FROM employees WHERE employee_id = ? AND active = TRUE")) {
            statement.setString(1, employeeId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    throw conflict("员工不存在或已停用：" + employeeId, null);
                }
            }
        }
    }

    private static Long findOwner(Connection connection, String employeeId) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT user_id FROM account_employee_binding WHERE employee_id = ?")) {
            statement.setString(1, employeeId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static void insert(
            Connection connection, long actorUserId, long userId, String employeeId)
            throws SQLException {
        String sql =
                """
                INSERT INTO account_employee_binding
                    (user_id, employee_id, source, revision, bound_by, bound_at, updated_at)
                VALUES (?, ?, 'MANUAL', 1, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setString(2, employeeId);
            statement.setLong(3, actorUserId);
            statement.executeUpdate();
        }
    }

    private static void update(
            Connection connection,
            long actorUserId,
            long userId,
            String employeeId,
            long currentRevision)
            throws SQLException {
        String sql =
                """
                UPDATE account_employee_binding
                SET employee_id = ?, revision = ?, bound_by = ?, bound_at = CURRENT_TIMESTAMP,
                    updated_at = CURRENT_TIMESTAMP
                WHERE user_id = ? AND revision = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, employeeId);
            statement.setLong(2, currentRevision + 1);
            statement.setLong(3, actorUserId);
            statement.setLong(4, userId);
            statement.setLong(5, currentRevision);
            if (statement.executeUpdate() == 0) {
                throw conflict("绑定已被其他管理员修改，请刷新后重试", Long.toString(currentRevision));
            }
        }
    }

    private static Optional<Binding> findInTx(Connection connection, long userId)
            throws SQLException {
        String sql =
                """
                SELECT user_id, employee_id, source, revision, bound_by, bound_at, updated_at
                FROM account_employee_binding WHERE user_id = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(mapBinding(rs)) : Optional.empty();
            }
        }
    }

    private static Binding mapBinding(ResultSet rs) throws SQLException {
        long boundBy = rs.getLong("bound_by");
        return new Binding(
                rs.getLong("user_id"),
                rs.getString("employee_id"),
                rs.getString("source"),
                rs.getLong("revision"),
                rs.wasNull() ? null : boundBy,
                rs.getObject("bound_at", LocalDateTime.class),
                rs.getObject("updated_at", LocalDateTime.class));
    }

    private static BindingView mapView(ResultSet rs) throws SQLException {
        String employeeId = rs.getString("employee_id");
        boolean bound = employeeId != null && !employeeId.isBlank();
        return new BindingView(
                rs.getLong("user_id"),
                rs.getString("username"),
                rs.getString("display_name"),
                bound ? employeeId : "",
                bound ? rs.getString("employee_name") : "",
                bound ? rs.getString("department") : "",
                bound ? rs.getLong("revision") : 0L,
                bound ? "ACTIVE" : "NONE",
                rs.getBoolean("active"));
    }

    private static String requireText(String value, String label) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            throw new PayrollConflictException("请填写" + label);
        }
        if (text.length() > 32) {
            throw new PayrollConflictException(label + "长度不能超过 32");
        }
        return text;
    }

    private static PayrollConflictException conflict(String message, String currentRevision) {
        return new PayrollConflictException(message, currentRevision);
    }
}
