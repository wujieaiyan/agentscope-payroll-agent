package io.agentscope.examples.payroll.web;

import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.prompt.PromptCatalog;
import io.agentscope.examples.payroll.prompt.PromptOverridePolicy;
import io.agentscope.examples.payroll.prompt.PromptOverrideStore;
import io.agentscope.examples.payroll.prompt.PromptSafetyAnchors;
import io.agentscope.examples.payroll.service.AuditService;
import io.agentscope.examples.payroll.service.AuthService;
import io.agentscope.examples.payroll.support.AuditContext;
import io.agentscope.examples.payroll.support.Permissions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 提示词覆盖管理接口（规格 G2）：列表、详情、版本时间线、保存、回滚、清除。
 *
 * <p>写入只对 {@code payroll.prompt.override.enabled=true} 且键在 {@code tunable-keys} 白名单内开放；
 * 覆盖正文必须保留基线中的安全锚点段落。所有写操作带 {@code revision}，冲突返回 409。
 */
@RestController
@RequestMapping("/api/prompts")
public class PromptAdminController {

    private final PromptOverrideStore store;
    private final AuthService authService;
    private final AuditService auditService;

    @Value("${payroll.prompt.override.enabled:false}")
    private boolean enabled = false;

    @Value("${payroll.prompt.override.rollout:off}")
    private String rollout = "off";

    @Value("${payroll.prompt.override.tunable-keys:}")
    private String tunableKeys = "";

    @Value("${payroll.prompt.override.instance-id:}")
    private String instanceId = "";

    public PromptAdminController(
            PromptOverrideStore store, AuthService authService, AuditService auditService) {
        this.store = store;
        this.authService = authService;
        this.auditService = auditService;
    }

    /** 目录 + 全局开关状态；前端据此决定是否显示「提示词」入口。 */
    @GetMapping
    @RequirePermission(Permissions.PROMPT_MANAGE)
    public ApiResponse list() {
        PromptOverridePolicy policy = policy();
        Map<String, PromptOverrideStore.Definition> definitions = new LinkedHashMap<>();
        for (PromptOverrideStore.Definition definition : store.definitions()) {
            definitions.put(definition.key(), definition);
        }
        List<Map<String, Object>> prompts = new ArrayList<>();
        for (String key : PromptCatalog.keys()) {
            PromptOverrideStore.Definition definition = definitions.get(key);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", key);
            item.put("baselinePath", PromptCatalog.baselinePath(key));
            item.put("tunable", policy.isTunable(key));
            item.put("overridden", definition != null);
            item.put("effective", definition != null && policy.shouldOverride(key));
            item.put("drifted", definition != null && drifted(definition));
            if (definition != null) {
                item.put("currentVersionNo", definition.currentVersionNo());
                item.put("revision", definition.revision());
                item.put("updatedBy", definition.updatedBy());
                item.put("updatedAt", definition.updatedAt());
            }
            prompts.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", policy.enabled());
        result.put("rollout", policy.rollout().describe());
        result.put("instanceId", policy.instanceId());
        result.put("tunableKeys", policy.tunableKeys());
        result.put("prompts", prompts);
        return ApiResponse.ok(result);
    }

    /** 详情：基线正文与当前覆盖正文并列，编辑器据此做「恢复基线 / 对比」。 */
    @GetMapping("/{key}")
    @RequirePermission(Permissions.PROMPT_MANAGE)
    public ApiResponse detail(@PathVariable String key) {
        requireKnown(key);
        PromptOverridePolicy policy = policy();
        String baseline = PromptCatalog.baseline(key);
        Optional<PromptOverrideStore.Definition> definition = store.definition(key);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", key);
        result.put("enabled", policy.enabled());
        result.put("tunable", policy.isTunable(key));
        result.put("effective", definition.isPresent() && policy.shouldOverride(key));
        result.put("baselinePath", PromptCatalog.baselinePath(key));
        result.put("baselineHash", PromptCatalog.baselineHash(key));
        result.put("baseline", baseline);
        result.put("anchors", PromptSafetyAnchors.requiredHeadings(baseline));
        result.put("drifted", definition.isPresent() && drifted(definition.get()));
        if (definition.isPresent()) {
            PromptOverrideStore.Definition row = definition.get();
            result.put("revision", row.revision());
            result.put("currentVersionNo", row.currentVersionNo());
            result.put("updatedBy", row.updatedBy());
            result.put("updatedAt", row.updatedAt());
            result.put("body", store.currentBody(key).orElse(""));
        } else {
            result.put("revision", 0);
            result.put("currentVersionNo", 0);
            result.put("body", "");
        }
        return ApiResponse.ok(result);
    }

    @GetMapping("/{key}/versions")
    @RequirePermission(Permissions.PROMPT_MANAGE)
    public ApiResponse versions(@PathVariable String key) {
        requireKnown(key);
        List<Map<String, Object>> versions = new ArrayList<>();
        for (PromptOverrideStore.Version version : store.versions(key)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("versionNo", version.versionNo());
            item.put("contentHash", version.contentHash());
            item.put("contentLength", version.contentLength());
            item.put("changeNote", version.changeNote());
            item.put("createdBy", version.createdBy());
            item.put("createdAt", version.createdAt());
            item.put("current", version.current());
            item.put("body", version.bodyMd());
            versions.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", key);
        result.put("total", versions.size());
        result.put("versions", versions);
        return ApiResponse.ok(result);
    }

    @PutMapping("/{key}")
    @RequirePermission(Permissions.PROMPT_MANAGE)
    public ApiResponse save(
            @PathVariable String key,
            @RequestBody SaveRequest request,
            @RequestParam(name = "revision", required = false) String revision,
            HttpServletRequest httpRequest) {
        AuditContext.markRevision(revision);
        requireWritable(key);
        String body = request == null ? "" : request.body();
        PromptSafetyAnchors.validate(PromptCatalog.baseline(key), body);
        PromptOverrideStore.Definition before = store.definition(key).orElse(null);
        PromptOverrideStore.Definition saved =
                store.save(
                        key,
                        PromptCatalog.baselinePath(key),
                        PromptCatalog.baselineHash(key),
                        body,
                        request == null ? "" : request.changeNote(),
                        operator(httpRequest),
                        revision);
        auditService.record(
                "prompt.save", "prompt_definition", key, summary(before, null), summary(saved, request));
        return ApiResponse.ok(view(saved));
    }

    @PostMapping("/{key}/rollback")
    @RequirePermission(Permissions.PROMPT_MANAGE)
    public ApiResponse rollback(
            @PathVariable String key,
            @RequestParam("versionNo") int versionNo,
            @RequestParam(name = "revision", required = false) String revision,
            HttpServletRequest httpRequest) {
        AuditContext.markRevision(revision);
        requireWritable(key);
        PromptOverrideStore.Definition before = store.definition(key).orElse(null);
        PromptOverrideStore.Definition restored =
                store.rollback(key, versionNo, operator(httpRequest), revision);
        auditService.record(
                "prompt.rollback",
                "prompt_definition",
                key,
                summary(before, null),
                summary(restored, null));
        return ApiResponse.ok(view(restored));
    }

    @DeleteMapping("/{key}")
    @RequirePermission(Permissions.PROMPT_MANAGE)
    public ApiResponse clear(
            @PathVariable String key,
            @RequestParam(name = "revision", required = false) String revision) {
        AuditContext.markRevision(revision);
        requireWritable(key);
        PromptOverrideStore.Definition before = store.definition(key).orElse(null);
        if (!store.clear(key, revision)) {
            throw new PayrollException("提示词覆盖不存在：" + key);
        }
        auditService.record(
                "prompt.clear", "prompt_definition", key, summary(before, null), Map.of("cleared", key));
        return ApiResponse.ok(Map.of("key", key, "cleared", true));
    }

    public record SaveRequest(String body, String changeNote) {}

    private PromptOverridePolicy policy() {
        return PromptOverridePolicy.of(enabled, rollout, tunableKeys, instanceId);
    }

    private void requireKnown(String key) {
        if (!PromptCatalog.known(key)) {
            throw new PayrollException("未知提示词：" + key);
        }
    }

    private void requireWritable(String key) {
        requireKnown(key);
        if (!enabled) {
            throw new PayrollException("提示词覆盖未启用（payroll.prompt.override.enabled=false）");
        }
        if (!policy().isTunable(key)) {
            throw new PayrollException("该提示词不在可覆盖白名单：" + key);
        }
    }

    private String operator(HttpServletRequest request) {
        return authService.currentUser(request).username();
    }

    private static boolean drifted(PromptOverrideStore.Definition definition) {
        String recorded = definition.baselineHash();
        if (recorded == null || recorded.isBlank()) {
            return false;
        }
        try {
            return !PromptCatalog.baselineHash(definition.key()).equals(recorded);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Map<String, Object> view(PromptOverrideStore.Definition definition) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", definition.key());
        result.put("revision", definition.revision());
        result.put("currentVersionNo", definition.currentVersionNo());
        result.put("updatedBy", definition.updatedBy());
        result.put("updatedAt", definition.updatedAt());
        return result;
    }

    /** 审计只留元信息与正文摘要，不把整篇正文写进审计表。 */
    private static Map<String, Object> summary(
            PromptOverrideStore.Definition definition, SaveRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (definition != null) {
            result.put("versionNo", definition.currentVersionNo());
            result.put("revision", definition.revision());
            result.put("updatedBy", definition.updatedBy());
        }
        if (request != null) {
            String body = request.body() == null ? "" : request.body();
            result.put("contentLength", body.length());
            result.put("changeNote", request.changeNote());
        }
        return result;
    }
}
