package io.agentscope.examples.payroll.web;

import io.agentscope.examples.payroll.ops.OpsMetricsService;
import io.agentscope.examples.payroll.support.Permissions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 运行监控只读接口：面板目录、分组数据与实例列表；PromQL 全部由服务端目录决定。 */
@RestController
@RequestMapping("/api/ops/metrics")
@RequirePermission(Permissions.OPS_READ)
public class OpsMetricsController {

    private final OpsMetricsService service;

    public OpsMetricsController(OpsMetricsService service) {
        this.service = service;
    }

    @GetMapping("/catalog")
    public ApiResponse catalog() {
        return ApiResponse.ok(service.catalog());
    }

    @GetMapping("/panels")
    public ApiResponse panels(
            @RequestParam(required = false) String group,
            @RequestParam(required = false) String range,
            @RequestParam(required = false) String instance,
            @RequestParam(required = false) String mode) {
        return ApiResponse.ok(service.panels(group, range, instance, mode));
    }

    @GetMapping("/instances")
    public ApiResponse instances() {
        return ApiResponse.ok(service.instances());
    }
}
