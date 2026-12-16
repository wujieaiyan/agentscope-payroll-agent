package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 角色、部门、用户与登录认证的读写。
 *
 * <p>行记录只承载原始列（JSON 字段保持字符串）；权限清洗、角色/部门校验等业务规则仍在
 * {@code JdbcAdminRepository} 内，Mapper 不理解 {@code Role}/{@code AppUser} 这类领域对象。
 */
public interface AdminMapper {

    record RoleRow(
            String code,
            String name,
            String description,
            String permissionsJson,
            boolean builtin,
            int userCount) {}

    record DepartmentRow(
            long id,
            String name,
            String description,
            boolean active,
            LocalDateTime createdAt,
            int employeeCount,
            int userCount) {}

    record UserRow(
            long id,
            String username,
            String displayName,
            String roleCode,
            String roleName,
            Long departmentId,
            String departmentName,
            boolean active,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            LocalDateTime lastLoginAt) {}

    record AccountRow(
            long id,
            String username,
            String displayName,
            String passwordHash,
            String roleCode,
            Long departmentId,
            boolean active) {}

    record AuthRow(
            long id,
            String username,
            String displayName,
            String roleCode,
            String roleName,
            Long departmentId,
            String departmentName,
            String permissionsJson) {}

    /** 部门 INSERT 的自增主键回填载体。 */
    class DepartmentInsert {
        private long id;
        private final String name;
        private final String description;
        private final LocalDateTime createdAt;

        public DepartmentInsert(String name, String description, LocalDateTime createdAt) {
            this.name = name;
            this.description = description;
            this.createdAt = createdAt;
        }

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public String getDescription() {
            return description;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }
    }

    /** 用户 INSERT 的自增主键回填载体。 */
    class UserInsert {
        private long id;
        private final String username;
        private final String displayName;
        private final String passwordHash;
        private final String roleCode;
        private final Long departmentId;
        private final boolean mustChangePassword;
        private final LocalDateTime createdAt;
        private final LocalDateTime updatedAt;

        public UserInsert(
                String username,
                String displayName,
                String passwordHash,
                String roleCode,
                Long departmentId,
                boolean mustChangePassword,
                LocalDateTime createdAt,
                LocalDateTime updatedAt) {
            this.username = username;
            this.displayName = displayName;
            this.passwordHash = passwordHash;
            this.roleCode = roleCode;
            this.departmentId = departmentId;
            this.mustChangePassword = mustChangePassword;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getUsername() {
            return username;
        }

        public String getDisplayName() {
            return displayName;
        }

        public String getPasswordHash() {
            return passwordHash;
        }

        public String getRoleCode() {
            return roleCode;
        }

        public Long getDepartmentId() {
            return departmentId;
        }

        public boolean isMustChangePassword() {
            return mustChangePassword;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }
    }

    List<RoleRow> roles();

    RoleRow findRole(@Param("code") String code);

    int insertRole(
            @Param("code") String code,
            @Param("name") String name,
            @Param("description") String description,
            @Param("permissionsJson") String permissionsJson,
            @Param("createdAt") LocalDateTime createdAt);

    int updateRole(
            @Param("code") String code,
            @Param("name") String name,
            @Param("description") String description,
            @Param("permissionsJson") String permissionsJson);

    int deleteRole(@Param("code") String code);

    List<DepartmentRow> departments(@Param("includeInactive") boolean includeInactive);

    DepartmentRow findDepartment(@Param("id") long id);

    int insertDepartment(DepartmentInsert row);

    int updateEmployeesDepartment(
            @Param("nextName") String nextName, @Param("previousName") String previousName);

    int updateDepartment(
            @Param("id") long id,
            @Param("name") String name,
            @Param("description") String description,
            @Param("active") boolean active);

    int deleteDepartment(@Param("id") long id);

    Integer departmentNameExists(
            @Param("name") String name, @Param("excludeId") Long excludeId);

    List<UserRow> users();

    List<UserRow> findUsers(@Param("ids") Collection<Long> ids);

    UserRow findUser(@Param("id") long id);

    AccountRow findAccount(@Param("id") long id);

    AccountRow findAccountByUsername(@Param("username") String username);

    Boolean passwordChangeRequired(@Param("id") long id);

    AuthRow findAuthUser(@Param("id") long id);

    int insertUser(UserInsert row);

    int updateUser(
            @Param("id") long id,
            @Param("displayName") String displayName,
            @Param("roleCode") String roleCode,
            @Param("departmentId") Long departmentId,
            @Param("active") boolean active,
            @Param("updatedAt") LocalDateTime updatedAt);

    int updatePassword(
            @Param("id") long id,
            @Param("passwordHash") String passwordHash,
            @Param("mustChangePassword") boolean mustChangePassword,
            @Param("updatedAt") LocalDateTime updatedAt);

    int touchLastLogin(@Param("id") long id, @Param("loginAt") LocalDateTime loginAt);

    int countActiveAdmins(@Param("roleCode") String roleCode);

    Integer findAdmin(@Param("roleCode") String roleCode);
}
