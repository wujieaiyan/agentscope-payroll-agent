package io.agentscope.examples.payroll.domain;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 提交给智能体运行期的身份快照：登录账号 + 员工档案绑定，不包含密码、权限明细、工资等敏感字段。
 *
 * <p>{@code version} 是前 11 个字段的 SHA-256 前 16 位十六进制，运行期重算一致才接受；
 * 快照只用于身份问答与提示词背景，不参与任何授权判定。
 */
public record IdentitySnapshot(
        @JsonProperty("user_id") long userId,
        String username,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("role_code") String roleCode,
        @JsonProperty("role_name") String roleName,
        @JsonProperty("department_id") Long departmentId,
        @JsonProperty("employee_id") String employeeId,
        @JsonProperty("employee_name") String employeeName,
        @JsonProperty("employee_department") String employeeDepartment,
        @JsonProperty("binding_status") String bindingStatus,
        @JsonProperty("binding_revision") long bindingRevision,
        String version) {

    public static final String BINDING_ACTIVE = "ACTIVE";
    public static final String BINDING_NONE = "NONE";

    public IdentitySnapshot {
        username = username == null ? "" : username.trim();
        displayName = displayName == null ? "" : displayName.trim();
        roleCode = roleCode == null ? "" : roleCode.trim();
        roleName = roleName == null ? "" : roleName.trim();
        employeeId = employeeId == null ? "" : employeeId.trim();
        employeeName = employeeName == null ? "" : employeeName.trim();
        employeeDepartment = employeeDepartment == null ? "" : employeeDepartment.trim();
        bindingStatus =
                BINDING_ACTIVE.equalsIgnoreCase(bindingStatus) ? BINDING_ACTIVE : BINDING_NONE;
        bindingRevision = Math.max(0L, bindingRevision);
        version = version == null ? "" : version.trim();
    }

    public boolean bound() {
        return BINDING_ACTIVE.equals(bindingStatus) && !employeeId.isBlank();
    }

    /** 由登录账号与绑定信息组装快照；未绑定或字段缺失时统一归一到 NONE。 */
    public static IdentitySnapshot of(
            AuthUser user,
            String employeeId,
            String employeeName,
            String employeeDepartment,
            long bindingRevision) {
        String empId = employeeId == null ? "" : employeeId.trim();
        boolean bound = !empId.isBlank();
        String status = bound ? BINDING_ACTIVE : BINDING_NONE;
        long revision = bound ? Math.max(1L, bindingRevision) : 0L;
        String version =
                computeVersion(
                        user.id(),
                        user.username(),
                        user.displayName(),
                        user.roleCode(),
                        user.roleName(),
                        user.departmentId(),
                        empId,
                        bound ? employeeName : "",
                        bound ? employeeDepartment : "",
                        status,
                        revision);
        return new IdentitySnapshot(
                user.id(),
                user.username(),
                user.displayName(),
                user.roleCode(),
                user.roleName(),
                user.departmentId(),
                empId,
                bound ? employeeName : "",
                bound ? employeeDepartment : "",
                status,
                revision,
                version);
    }

    public static String computeVersion(
            long userId,
            String username,
            String displayName,
            String roleCode,
            String roleName,
            Long departmentId,
            String employeeId,
            String employeeName,
            String employeeDepartment,
            String bindingStatus,
            long bindingRevision) {
        String canonical =
                String.join(
                        "\u0001",
                        Long.toString(userId),
                        nullToEmpty(username),
                        nullToEmpty(displayName),
                        nullToEmpty(roleCode),
                        nullToEmpty(roleName),
                        departmentId == null ? "" : Long.toString(departmentId),
                        nullToEmpty(employeeId),
                        nullToEmpty(employeeName),
                        nullToEmpty(employeeDepartment),
                        nullToEmpty(bindingStatus),
                        Long.toString(bindingRevision));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    /** 重算快照签名并与携带值比较，用于运行期校验；快照缺字段时返回 false。 */
    public boolean versionMatches() {
        if (version == null || version.isBlank()) {
            return false;
        }
        return version.equals(
                computeVersion(
                        userId,
                        username,
                        displayName,
                        roleCode,
                        roleName,
                        departmentId,
                        employeeId,
                        employeeName,
                        employeeDepartment,
                        bindingStatus,
                        bindingRevision));
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
