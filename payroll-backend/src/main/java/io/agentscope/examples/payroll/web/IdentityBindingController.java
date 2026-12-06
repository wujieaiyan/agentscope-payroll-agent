package io.agentscope.examples.payroll.web;

import io.agentscope.examples.payroll.db.EmployeeBindingStore;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import io.agentscope.examples.payroll.service.AuditService;
import io.agentscope.examples.payroll.service.AuthService;
import io.agentscope.examples.payroll.support.Permissions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 账号与员工档案的绑定维护：一账号至多一条、一员工只归属一个账号，写路径按 revision 判并发。 */
@RestController
@RequestMapping("/api/admin/identity/bindings")
public class IdentityBindingController {

    private final EmployeeBindingStore store;
    private final AuthService authService;
    private final AuditService auditService;

    public IdentityBindingController(
            EmployeeBindingStore store, AuthService authService, AuditService auditService) {
        this.store = store;
        this.authService = authService;
        this.auditService = auditService;
    }

    @GetMapping
    @RequirePermission(Permissions.USER_MANAGE)
    public ApiResponse list(@RequestParam(name = "query", required = false) String query) {
        return ApiResponse.ok(store.search(query));
    }

    @PutMapping("/{userId}")
    @RequirePermission(Permissions.USER_MANAGE)
    public ApiResponse bind(
            @PathVariable long userId,
            @RequestBody(required = false) BindingRequest body,
            HttpServletRequest request) {
        BindingRequest values =
                body == null ? new BindingRequest(null, null) : body;
        EmployeeBindingStore.Binding before = store.find(userId).orElse(null);
        EmployeeBindingStore.Binding saved =
                store.upsert(operatorId(request), userId, values.employeeId(), values.revision());
        auditService.record(
                "identity.binding.upsert",
                "account_employee_binding",
                Long.toString(userId),
                before,
                saved);
        return ApiResponse.ok(
                Map.of(
                        "user_id", saved.userId(),
                        "employee_id", saved.employeeId(),
                        "source", saved.source(),
                        "revision", saved.revision(),
                        "binding_status", "ACTIVE"));
    }

    @DeleteMapping("/{userId}")
    @RequirePermission(Permissions.USER_MANAGE)
    public ApiResponse revoke(
            @PathVariable long userId,
            @RequestParam(name = "revision", required = false) Long revision) {
        EmployeeBindingStore.Binding removed =
                store.revoke(userId, revision)
                        .orElseThrow(() -> new PayrollNotFoundException("账号未绑定员工：" + userId));
        auditService.record(
                "identity.binding.revoke",
                "account_employee_binding",
                Long.toString(userId),
                removed,
                Map.of("revoked", true));
        return ApiResponse.ok(
                Map.of(
                        "user_id", userId,
                        "employee_id", removed.employeeId(),
                        "binding_status", "NONE"));
    }

    private long operatorId(HttpServletRequest request) {
        return authService.currentUser(request).id();
    }

    public record BindingRequest(String employeeId, Long revision) {}
}
