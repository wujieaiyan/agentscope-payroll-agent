package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.kb.KbDtos.SaveFaqRequest;
import io.agentscope.examples.payroll.service.AuthService;
import io.agentscope.examples.payroll.support.Permissions;
import io.agentscope.examples.payroll.web.ApiResponse;
import io.agentscope.examples.payroll.web.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 知识库 FAQ 管理接口。 */
@RestController
@RequestMapping("/api/kb/series/{seriesId}/faqs")
@RequirePermission(Permissions.KB_READ)
public class KbFaqController {

    private final KbFaqService faqService;
    private final AuthService authService;

    public KbFaqController(KbFaqService faqService, AuthService authService) {
        this.faqService = faqService;
        this.authService = authService;
    }

    @GetMapping
    public ApiResponse list(
            @PathVariable long seriesId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        return ApiResponse.ok(faqService.list(seriesId, keyword, status, page, size, user));
    }

    @PostMapping
    public ApiResponse create(
            @PathVariable long seriesId,
            @RequestBody SaveFaqRequest body,
            HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        return ApiResponse.ok(faqService.create(seriesId, body, user));
    }

    @PutMapping("/{faqId}")
    public ApiResponse update(
            @PathVariable long seriesId,
            @PathVariable long faqId,
            @RequestParam(name = "revision") long revision,
            @RequestBody SaveFaqRequest body,
            HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        return ApiResponse.ok(faqService.update(seriesId, faqId, revision, body, user));
    }

    @DeleteMapping("/{faqId}")
    public ApiResponse delete(
            @PathVariable long seriesId,
            @PathVariable long faqId,
            @RequestParam(name = "revision") long revision,
            HttpServletRequest request) {
        AuthUser user = authService.currentUser(request);
        faqService.delete(seriesId, faqId, revision, user);
        return ApiResponse.ok(null);
    }
}
