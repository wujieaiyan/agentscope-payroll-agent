package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.service.AuthService;
import io.agentscope.examples.payroll.support.Permissions;
import io.agentscope.examples.payroll.web.ApiResponse;
import io.agentscope.examples.payroll.web.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** ES 索引同步全局总览：仅平台管理员可见。 */
@RestController
@RequestMapping("/api/kb/es-sync")
@RequirePermission(Permissions.KB_READ)
public class KbEsSyncAdminController {

    private final KbEsSyncOpsService opsService;
    private final AuthService authService;

    public KbEsSyncAdminController(KbEsSyncOpsService opsService, AuthService authService) {
        this.opsService = opsService;
        this.authService = authService;
    }

    @GetMapping("/overview")
    public ApiResponse overview(HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        return ApiResponse.ok(opsService.overview(user));
    }
}
