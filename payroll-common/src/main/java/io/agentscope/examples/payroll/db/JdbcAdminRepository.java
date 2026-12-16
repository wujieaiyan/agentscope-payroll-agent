package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.AdminMapper;
import io.agentscope.examples.payroll.db.mapper.AdminMapper.AccountRow;
import io.agentscope.examples.payroll.db.mapper.AdminMapper.AuthRow;
import io.agentscope.examples.payroll.db.mapper.AdminMapper.DepartmentInsert;
import io.agentscope.examples.payroll.db.mapper.AdminMapper.DepartmentRow;
import io.agentscope.examples.payroll.db.mapper.AdminMapper.RoleRow;
import io.agentscope.examples.payroll.db.mapper.AdminMapper.UserInsert;
import io.agentscope.examples.payroll.db.mapper.AdminMapper.UserRow;
import io.agentscope.examples.payroll.domain.AppUser;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.Department;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.Role;
import io.agentscope.examples.payroll.domain.UserAccount;
import io.agentscope.examples.payroll.support.JsonSupport;
import io.agentscope.examples.payroll.support.Permissions;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 用户、角色、部门与登录认证的仓储：SQL 在 {@link AdminMapper}，这里保留校验与 JSON 清洗。 */
public class JdbcAdminRepository {

    private static final Pattern USERNAME = Pattern.compile("[a-z0-9_.-]{3,32}");
    private static final Pattern ROLE_CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,31}");
    private static final int MIN_PASSWORD = 6;

    private final AdminMapper mapper;

    public JdbcAdminRepository(AdminMapper mapper) {
        this.mapper = mapper;
    }

    // ---------------------------------------------------------------- 角色

    public List<Role> roles() {
        return call(
                "查询角色失败：",
                () -> mapper.roles().stream().map(JdbcAdminRepository::toRole).toList());
    }

    public Optional<Role> findRole(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return call(
                "查询角色失败：",
                () ->
                        Optional.ofNullable(mapper.findRole(code.trim().toUpperCase(Locale.ROOT)))
                                .map(JdbcAdminRepository::toRole));
    }

    public Role createRole(String code, String name, String description, Set<String> permissions) {
        String normalized = normalizeRoleCode(code);
        if (findRole(normalized).isPresent()) {
            throw new PayrollException("角色编码已存在：" + normalized);
        }
        call(
                "创建角色失败：",
                () ->
                        mapper.insertRole(
                                normalized,
                                requireText(name, "角色名称", 64),
                                optionalText(description, 200),
                                JsonSupport.toJson(Permissions.sanitize(permissions)),
                                LocalDateTime.now()));
        return findRole(normalized).orElseThrow(() -> new IllegalStateException("角色保存后无法读取"));
    }

    public Role updateRole(String code, String name, String description, Set<String> permissions) {
        Role existing = findRole(code).orElseThrow(() -> new PayrollException("角色不存在：" + code));
        if (existing.builtin()) {
            throw new PayrollException("内置角色不允许修改");
        }
        call(
                "更新角色失败：",
                () ->
                        mapper.updateRole(
                                existing.code(),
                                requireText(name, "角色名称", 64),
                                optionalText(description, 200),
                                JsonSupport.toJson(Permissions.sanitize(permissions))));
        return findRole(existing.code()).orElseThrow();
    }

    public void deleteRole(String code) {
        Role role = findRole(code).orElseThrow(() -> new PayrollException("角色不存在：" + code));
        if (role.builtin()) {
            throw new PayrollException("内置角色不允许删除");
        }
        if (role.userCount() > 0) {
            throw new PayrollException("仍有用户使用角色 " + role.code() + "，请先调整用户角色");
        }
        call("删除角色失败：", () -> mapper.deleteRole(role.code()));
    }

    // ---------------------------------------------------------------- 部门

    public List<Department> departments(boolean includeInactive) {
        return call(
                "查询部门失败：",
                () ->
                        mapper.departments(includeInactive).stream()
                                .map(JdbcAdminRepository::toDepartment)
                                .toList());
    }

    public Optional<Department> findDepartment(long id) {
        return call(
                "查询部门失败：",
                () -> Optional.ofNullable(mapper.findDepartment(id)).map(JdbcAdminRepository::toDepartment));
    }

    public Department createDepartment(String name, String description) {
        String normalized = requireText(name, "部门名称", 64);
        if (departmentNameExists(normalized, null)) {
            throw new PayrollException("部门已存在：" + normalized);
        }
        DepartmentInsert insert =
                new DepartmentInsert(normalized, optionalText(description, 200), LocalDateTime.now());
        call("创建部门失败：", () -> mapper.insertDepartment(insert));
        return findDepartment(insert.getId()).orElseThrow();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Department updateDepartment(
            long id, String name, String description, boolean active) {
        Department existing =
                findDepartment(id).orElseThrow(() -> new PayrollException("部门不存在：" + id));
        String normalized = requireText(name, "部门名称", 64);
        if (departmentNameExists(normalized, id)) {
            throw new PayrollException("部门已存在：" + normalized);
        }
        call(
                "更新部门失败：",
                () -> {
                    if (!existing.name().equals(normalized)) {
                        mapper.updateEmployeesDepartment(normalized, existing.name());
                    }
                    return mapper.updateDepartment(
                            id, normalized, optionalText(description, 200), active);
                });
        return findDepartment(id).orElseThrow();
    }

    public void deleteDepartment(long id) {
        Department department =
                findDepartment(id).orElseThrow(() -> new PayrollException("部门不存在：" + id));
        if (department.userCount() > 0) {
            throw new PayrollException("仍有用户归属部门 " + department.name() + "，请先调整用户");
        }
        if (department.employeeCount() > 0) {
            throw new PayrollException("仍有员工归属部门 " + department.name() + "，请先调整员工档案");
        }
        call("删除部门失败：", () -> mapper.deleteDepartment(id));
    }

    private boolean departmentNameExists(String name, Long excludeId) {
        return call(
                "校验部门名称失败：", () -> mapper.departmentNameExists(name, excludeId) != null);
    }

    // ---------------------------------------------------------------- 用户

    public List<AppUser> users() {
        return call(
                "查询用户失败：",
                () -> mapper.users().stream().map(JdbcAdminRepository::toUser).toList());
    }

    public List<AppUser> findUsers(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return call(
                "查询用户失败：",
                () -> mapper.findUsers(new ArrayList<>(ids)).stream()
                        .map(JdbcAdminRepository::toUser)
                        .toList());
    }

    public Optional<AppUser> findUser(long id) {
        return call(
                "查询用户失败：",
                () -> Optional.ofNullable(mapper.findUser(id)).map(JdbcAdminRepository::toUser));
    }

    public Optional<UserAccount> findAccount(long id) {
        return call(
                "查询用户失败：",
                () ->
                        Optional.ofNullable(mapper.findAccount(id))
                                .map(JdbcAdminRepository::toAccount));
    }

    public Optional<UserAccount> findAccountByUsername(String username) {
        String normalized = normalizeUsername(username);
        return call(
                "查询用户失败：",
                () ->
                        Optional.ofNullable(mapper.findAccountByUsername(normalized))
                                .map(JdbcAdminRepository::toAccount));
    }

    /** 是否需要先修改初始密码；未知用户按不需要处理。 */
    public boolean isPasswordChangeRequired(long id) {
        Boolean required = call("查询改密标记失败：", () -> mapper.passwordChangeRequired(id));
        return required != null && required;
    }

    public Optional<AuthUser> findAuthUser(long id) {
        return call(
                "查询用户权限失败：",
                () -> Optional.ofNullable(mapper.findAuthUser(id)).map(JdbcAdminRepository::toAuthUser));
    }

    public AppUser createUser(
            String username,
            String displayName,
            String passwordHash,
            String roleCode,
            Long departmentId,
            boolean mustChangePassword) {
        String normalized = normalizeUsername(username);
        if (findAccountByUsername(normalized).isPresent()) {
            throw new PayrollException("用户名已存在：" + normalized);
        }
        requireRole(roleCode);
        requireDepartment(departmentId);
        LocalDateTime now = LocalDateTime.now();
        UserInsert insert =
                new UserInsert(
                        normalized,
                        requireText(displayName, "姓名", 64),
                        passwordHash,
                        roleCode,
                        departmentId,
                        mustChangePassword,
                        now,
                        now);
        call("创建用户失败：", () -> mapper.insertUser(insert));
        return findUser(insert.getId()).orElseThrow();
    }

    public AppUser updateUser(
            long actingUserId,
            long id,
            String displayName,
            String roleCode,
            Long departmentId,
            boolean active) {
        UserAccount target =
                findAccount(id).orElseThrow(() -> new PayrollException("用户不存在：" + id));
        if (!active && id == actingUserId) {
            throw new PayrollException("不能停用当前登录账号");
        }
        if (!target.roleCode().equals(roleCode) && id == actingUserId) {
            throw new PayrollException("不能修改当前登录账号的角色");
        }
        requireRole(roleCode);
        requireDepartment(departmentId);
        boolean losesAdmin =
                Permissions.ROLE_ADMIN.equals(target.roleCode())
                        && (!active || !Permissions.ROLE_ADMIN.equals(roleCode));
        if (losesAdmin && target.active() && countActiveAdmins() <= 1) {
            throw new PayrollException("系统至少需要保留一名启用状态的管理员");
        }
        call(
                "更新用户失败：",
                () ->
                        mapper.updateUser(
                                id,
                                requireText(displayName, "姓名", 64),
                                roleCode,
                                departmentId,
                                active,
                                LocalDateTime.now()));
        return findUser(id).orElseThrow();
    }

    /** 用户自助改密：更新密码的同时清除首改密标记。 */
    public void updatePassword(long id, String passwordHash) {
        updatePassword(id, passwordHash, false);
    }

    /** 管理员重置密码：可再次要求用户下次登录先改密。 */
    public void resetPassword(long id, String passwordHash, boolean mustChangePassword) {
        updatePassword(id, passwordHash, mustChangePassword);
    }

    private void updatePassword(long id, String passwordHash, boolean mustChangePassword) {
        call(
                "更新密码失败：",
                () ->
                        mapper.updatePassword(
                                id, passwordHash, mustChangePassword, LocalDateTime.now()));
    }

    public void touchLastLogin(long id) {
        call("更新登录时间失败：", () -> mapper.touchLastLogin(id, LocalDateTime.now()));
    }

    private int countActiveAdmins() {
        return call(
                "统计管理员失败：", () -> mapper.countActiveAdmins(Permissions.ROLE_ADMIN));
    }

    /** 首次启动时创建 admin 账号；已存在任何管理员时不覆盖。 */
    public boolean ensureAdminUser(String passwordHash) {
        if (call("检查管理员账号失败：", () -> mapper.findAdmin(Permissions.ROLE_ADMIN)) != null) {
            return false;
        }
        if (findAccountByUsername("admin").isPresent()) {
            return false;
        }
        // 引导管理员密码由部署方通过环境变量预置，属存量账号语义，不强制首改密。
        createUser("admin", "系统管理员", passwordHash, Permissions.ROLE_ADMIN, null, false);
        return true;
    }

    private void requireRole(String roleCode) {
        if (findRole(roleCode).isEmpty()) {
            throw new PayrollException("角色不存在：" + roleCode);
        }
    }

    private void requireDepartment(Long departmentId) {
        if (departmentId == null) {
            return;
        }
        Department department =
                findDepartment(departmentId)
                        .orElseThrow(() -> new PayrollException("部门不存在：" + departmentId));
        if (!department.active()) {
            throw new PayrollException("部门已停用：" + department.name());
        }
    }

    public static String normalizeUsername(String username) {
        String value = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        if (!USERNAME.matcher(value).matches()) {
            throw new PayrollException("用户名需为 3-32 位小写字母、数字或 _ . -");
        }
        return value;
    }

    public static String validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD) {
            throw new PayrollException("密码至少 " + MIN_PASSWORD + " 位");
        }
        if (password.length() > 72) {
            throw new PayrollException("密码不能超过 72 位");
        }
        return password;
    }

    private static String normalizeRoleCode(String code) {
        String value = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (!ROLE_CODE.matcher(value).matches()) {
            throw new PayrollException("角色编码需为 2-32 位大写字母、数字或下划线");
        }
        return value;
    }

    private static String requireText(String value, String label, int max) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            throw new PayrollException(label + "不能为空");
        }
        if (text.length() > max) {
            throw new PayrollException(label + "不能超过 " + max + " 个字符");
        }
        return text;
    }

    private static String optionalText(String value, int max) {
        String text = value == null ? "" : value.trim();
        if (text.length() > max) {
            throw new PayrollException("说明不能超过 " + max + " 个字符");
        }
        return text;
    }

    private static <T> T call(String message, Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException e) {
            throw new IllegalStateException(message + e.getMessage(), e);
        }
    }

    private static Role toRole(RoleRow row) {
        return new Role(
                row.code(),
                row.name(),
                row.description(),
                permissions(row.permissionsJson()),
                row.builtin(),
                row.userCount());
    }

    private static Department toDepartment(DepartmentRow row) {
        return new Department(
                row.id(),
                row.name(),
                row.description(),
                row.active(),
                row.createdAt(),
                row.employeeCount(),
                row.userCount());
    }

    private static AppUser toUser(UserRow row) {
        return new AppUser(
                row.id(),
                row.username(),
                row.displayName(),
                row.roleCode(),
                row.roleName(),
                row.departmentId(),
                row.departmentName(),
                row.active(),
                row.createdAt(),
                row.updatedAt(),
                row.lastLoginAt());
    }

    private static UserAccount toAccount(AccountRow row) {
        return new UserAccount(
                row.id(),
                row.username(),
                row.displayName(),
                row.passwordHash(),
                row.roleCode(),
                row.departmentId(),
                row.active());
    }

    private static AuthUser toAuthUser(AuthRow row) {
        return new AuthUser(
                row.id(),
                row.username(),
                row.displayName(),
                row.roleCode(),
                row.roleName(),
                row.departmentId(),
                row.departmentName(),
                permissions(row.permissionsJson()));
    }

    private static Set<String> permissions(String json) {
        if (json == null || json.isBlank()) {
            return Set.of();
        }
        String[] values = JsonSupport.fromJson(json, String[].class);
        return Permissions.sanitize(new LinkedHashSet<>(Arrays.asList(values)));
    }
}
