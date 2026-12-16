package io.agentscope.examples.payroll.web;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.backend.PayrollBackendConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.session.web.http.SessionRepositoryFilter;

class AuditFilterOrderTest {

    @Test
    @DisplayName("审计过滤器晚于 Spring Session 过滤器，Redis 会话下才能解析到登录用户")
    void runsAfterSpringSessionFilter() {
        FilterRegistrationBean<?> registration =
                new PayrollBackendConfiguration().auditFilter(null, null);

        assertTrue(
                registration.getOrder() > SessionRepositoryFilter.DEFAULT_ORDER,
                "AuditFilter 必须晚于 SessionRepositoryFilter，否则审计操作者为空");
    }
}
