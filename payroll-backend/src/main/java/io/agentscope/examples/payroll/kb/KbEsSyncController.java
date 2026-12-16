package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.service.AuthService;
import io.agentscope.examples.payroll.support.Permissions;
import io.agentscope.examples.payroll.web.ApiResponse;
import io.agentscope.examples.payroll.web.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 系列级 ES 索引同步接口：摘要、手动对账与失败重试（规格 §5.5）。 */
@RestController
@RequestMapping("/api/kb/series/{seriesId}/es-sync")
@RequirePermission(Permissions.KB_READ)
public class KbEsSyncController {

    private final KbEsSyncOpsService opsService;
    private final AuthService authService;

    public KbEsSyncController(KbEsSyncOpsService opsService, AuthService authService) {
        this.opsService = opsService;
        this.authService = authService;
    }

    @GetMapping("/summary")
    public ApiResponse summary(@PathVariable long seriesId, HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        return ApiResponse.ok(opsService.summary(seriesId, user));
    }

    @PostMapping("/reconcile")
    public ApiResponse reconcile(@PathVariable long seriesId, HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        return ApiResponse.ok(opsService.reconcile(seriesId, user));
    }

    @PostMapping("/retry")
    public ApiResponse retry(@PathVariable long seriesId, HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        return ApiResponse.ok(opsService.retry(seriesId, user));
    }
}
