package io.agentscope.examples.payroll.support;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 管理台权限码与内置角色定义。角色权限以权限码集合存储，接口按需声明。 */
public final class Permissions {

    public static final String EMPLOYEE_READ = "employee:read";
    public static final String EMPLOYEE_WRITE = "employee:write";
    public static final String REVIEW_READ = "review:read";
    public static final String REVIEW_WRITE = "review:write";
    public static final String POLICY_READ = "policy:read";
    public static final String POLICY_WRITE = "policy:write";
    public static final String ATTENDANCE_READ = "attendance:read";
    public static final String ATTENDANCE_WRITE = "attendance:write";
    public static final String PAYROLL_READ = "payroll:read";
    public static final String PAYROLL_WRITE = "payroll:write";
    public static final String PAYROLL_APPROVE = "payroll:approve";
    public static final String APPROVAL_MANAGE = "approval:manage";
    public static final String IMPORT_USE = "import:use";
    public static final String CHAT_USE = "chat:use";
    public static final String DEPARTMENT_READ = "department:read";
    public static final String DEPARTMENT_MANAGE = "department:manage";
    public static final String ROLE_READ = "role:read";
    public static final String ROLE_MANAGE = "role:manage";
    public static final String USER_MANAGE = "user:manage";
    public static final String AUDIT_READ = "audit:read";
    public static final String USAGE_READ = "usage:read";
    public static final String OPS_READ = "ops:read";
    public static final String AGENT_MANAGE = "agent:manage";
    public static final String SKILL_MANAGE = "skill:manage";
    public static final String SKILL_APPROVE = "skill:approve";
    public static final String FLOW_MANAGE = "flow:manage";
    public static final String KB_READ = "kb:read";
    public static final String KB_CREATE = "kb:create";
    public static final String KB_MANAGE = "kb:manage";
    public static final String PROFILE_READ = "profile:read";
    public static final String PROFILE_WRITE = "profile:write";
    public static final String PROFILE_MANAGE = "profile:manage";
    public static final String PROMPT_MANAGE = "prompt:manage";

    public static final String ROLE_ADMIN = "ADMIN";
    public static final String ROLE_HR = "HR";
    public static final String ROLE_VIEWER = "VIEWER";

    private static final Map<String, String> LABELS = labels();
    private static final Set<String> ALL = Set.copyOf(LABELS.keySet());

    private static final Set<String> HR =
            Set.of(
                    EMPLOYEE_READ,
                    EMPLOYEE_WRITE,
                    REVIEW_READ,
                    REVIEW_WRITE,
                    POLICY_READ,
                    ATTENDANCE_READ,
                    ATTENDANCE_WRITE,
                    PAYROLL_READ,
                    PAYROLL_WRITE,
                    PAYROLL_APPROVE,
                    IMPORT_USE,
                    CHAT_USE,
                    DEPARTMENT_READ,
                    ROLE_READ,
                    KB_READ,
                    KB_CREATE,
                    PROFILE_READ,
                    PROFILE_WRITE);

    private static final Set<String> VIEWER =
            Set.of(
                    EMPLOYEE_READ,
                    REVIEW_READ,
                    POLICY_READ,
                    ATTENDANCE_READ,
                    PAYROLL_READ,
                    DEPARTMENT_READ,
                    ROLE_READ,
                    CHAT_USE,
                    KB_READ,
                    PROFILE_READ,
                    PROFILE_WRITE);

    private Permissions() {
    }

    public static Set<String> all() {
        return ALL;
    }

    public static Map<String, String> labels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(EMPLOYEE_READ, "查看员工");
        labels.put(EMPLOYEE_WRITE, "维护员工");
        labels.put(REVIEW_READ, "查看考核");
        labels.put(REVIEW_WRITE, "维护考核");
        labels.put(POLICY_READ, "查看城市政策");
        labels.put(POLICY_WRITE, "维护城市政策");
        labels.put(ATTENDANCE_READ, "查看考勤");
        labels.put(ATTENDANCE_WRITE, "维护考勤");
        labels.put(PAYROLL_READ, "查看工资批次");
        labels.put(PAYROLL_WRITE, "核算/出账/发送");
        labels.put(PAYROLL_APPROVE, "审批工资批次");
        labels.put(APPROVAL_MANAGE, "管理审批链");
        labels.put(IMPORT_USE, "Excel 导入");
        labels.put(CHAT_USE, "使用智能问答");
        labels.put(DEPARTMENT_READ, "查看部门");
        labels.put(DEPARTMENT_MANAGE, "管理部门");
        labels.put(ROLE_READ, "查看角色");
        labels.put(ROLE_MANAGE, "管理角色");
        labels.put(USER_MANAGE, "管理用户");
        labels.put(AUDIT_READ, "查看审计日志");
        labels.put(USAGE_READ, "查看用量看板");
        labels.put(OPS_READ, "查看运行监控");
        labels.put(AGENT_MANAGE, "管理智能体");
        labels.put(SKILL_MANAGE, "管理技能");
        labels.put(SKILL_APPROVE, "审批技能发布");
        labels.put(FLOW_MANAGE, "管理流程编排");
        labels.put(KB_READ, "查看知识库");
        labels.put(KB_CREATE, "新建知识库");
        labels.put(KB_MANAGE, "管理知识库");
        labels.put(PROFILE_READ, "查看我的工作偏好");
        labels.put(PROFILE_WRITE, "维护我的工作偏好");
        labels.put(PROFILE_MANAGE, "合规删除工作偏好");
        labels.put(PROMPT_MANAGE, "管理提示词覆盖");
        return labels;
    }

    public static String label(String code) {
        return LABELS.getOrDefault(code, code);
    }

    public static boolean known(String code) {
        return code != null && LABELS.containsKey(code);
    }

    public static int builtinRank(String code) {
        return switch (code) {
            case ROLE_ADMIN -> 0;
            case ROLE_HR -> 1;
            case ROLE_VIEWER -> 2;
            default -> 99;
        };
    }

    public static Map<String, Set<String>> builtinRolePermissions() {
        Map<String, Set<String>> roles = new LinkedHashMap<>();
        roles.put(ROLE_ADMIN, ALL);
        roles.put(ROLE_HR, HR);
        roles.put(ROLE_VIEWER, VIEWER);
        return roles;
    }

    public static Set<String> sanitize(Set<String> permissions) {
        Set<String> result = new LinkedHashSet<>();
        if (permissions != null) {
            permissions.stream()
                    .filter(Permissions::known)
                    .sorted((a, b) -> Integer.compare(index(a), index(b)))
                    .forEach(result::add);
        }
        return result;
    }

    private static List<String> order() {
        return List.copyOf(LABELS.keySet());
    }

    private static int index(String code) {
        int index = order().indexOf(code);
        return index < 0 ? Integer.MAX_VALUE : index;
    }
}
