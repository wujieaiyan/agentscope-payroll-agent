package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.DemoDataSeederMapper;
import io.agentscope.examples.payroll.domain.AttendanceSummary;
import io.agentscope.examples.payroll.domain.Employee;
import io.agentscope.examples.payroll.domain.MonthlyVariablePay;
import io.agentscope.examples.payroll.domain.PayrollPolicy;
import io.agentscope.examples.payroll.repository.JsonPayrollRepository;
import io.agentscope.examples.payroll.support.JsonSupport;
import io.agentscope.examples.payroll.support.Permissions;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 首次启动写入演示数据（M7 由 Mapper 重写）：城市政策、员工/考勤/浮动薪酬、部门与内置角色、
 * 默认审批链。所有写入只在目标数据缺失时补齐，不覆盖管理台已经维护的内容。
 */
public final class DemoDataSeeder {

    private final DemoDataSeederMapper mapper;
    private final TransactionTemplate transactionTemplate;

    public DemoDataSeeder(DemoDataSeederMapper mapper, PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public void seed() {
        transactionTemplate.executeWithoutResult(
                status -> {
                    seedCityPolicies();
                    seedReferenceData();
                    seedIdentityData();
                    seedApprovalFlows();
                });
    }

    private void seedCityPolicies() {
        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<String, PayrollPolicy> entry : demoCityPolicies().entrySet()) {
            mapper.insertCityPolicyIfAbsent(
                    entry.getKey(), JsonSupport.toJson(entry.getValue()), now);
        }
    }

    /** 仅在员工表为空时导入演示数据，避免覆盖管理台已经维护的内容。 */
    private void seedReferenceData() {
        if (mapper.countEmployees() > 0) {
            seedReviewPlaceholders();
            return;
        }
        JsonPayrollRepository demo = JsonPayrollRepository.demo();
        LocalDateTime now = LocalDateTime.now();
        for (Employee employee : demo.employees()) {
            mapper.insertEmployee(
                    employee.employeeId(),
                    employee.name(),
                    employee.department(),
                    employee.position(),
                    employee.baseSalary(),
                    employee.positionAllowance(),
                    employee.housingFundRate(),
                    employee.socialInsuranceBase(),
                    employee.specialAdditionalDeduction(),
                    employee.hireDate(),
                    employee.bankAccountMasked(),
                    employee.email(),
                    employee.city(),
                    now);
        }

        YearMonth through = demo.dataThroughPeriod();
        for (Employee employee : demo.employees()) {
            for (YearMonth month = YearMonth.from(employee.hireDate());
                    !month.isAfter(through);
                    month = month.plusMonths(1)) {
                AttendanceSummary attendance =
                        demo.findAttendance(employee.employeeId(), month).orElse(null);
                if (attendance == null) {
                    continue;
                }
                mapper.insertAttendance(
                        attendance.employeeId(),
                        attendance.period(),
                        attendance.personalLeaveDays(),
                        attendance.sickLeaveDays(),
                        attendance.absentDays(),
                        attendance.weekdayOvertimeHours(),
                        attendance.restDayOvertimeHours(),
                        attendance.holidayOvertimeHours());
            }
        }

        for (Employee employee : demo.employees()) {
            for (YearMonth month = YearMonth.from(employee.hireDate());
                    !month.isAfter(through);
                    month = month.plusMonths(1)) {
                MonthlyVariablePay pay = demo.findVariablePay(employee.employeeId(), month);
                if (pay.performanceBonus().signum() == 0 && pay.otherAllowance().signum() == 0) {
                    continue;
                }
                mapper.insertVariablePay(
                        pay.employeeId(),
                        pay.period(),
                        pay.performanceBonus(),
                        pay.otherAllowance());
            }
        }
        seedReviewPlaceholders();
    }

    /** 演示考核记录，系数统一为 1，不改变既有核算口径。 */
    private void seedReviewPlaceholders() {
        if (mapper.countPerformanceReviews() > 0) {
            return;
        }
        String period = mapper.maxAttendancePeriod();
        if (period == null) {
            return;
        }
        Map<String, BigDecimalScore> scores = new LinkedHashMap<>();
        scores.put("EMP001", new BigDecimalScore("92.00", "交付稳定，负责核心链路"));
        scores.put("EMP002", new BigDecimalScore("88.00", "完成季度销售目标"));
        scores.put("EMP003", new BigDecimalScore("78.00", "产能达标，安全零事故"));
        scores.put("EMP004", new BigDecimalScore("90.00", "月结准确率 100%"));
        scores.put("EMP005", new BigDecimalScore("85.00", "入职后快速接手算法模块"));
        scores.put("EMP006", new BigDecimalScore("82.00", "招聘完成率达标"));
        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<String, BigDecimalScore> entry : scores.entrySet()) {
            mapper.upsertPerformanceReview(
                    entry.getKey(),
                    period,
                    entry.getValue().score(),
                    entry.getValue().comment(),
                    now);
        }
    }

    /** 部门与内置角色只在缺失时补齐，不覆盖管理台已经调整过的数据。 */
    private void seedIdentityData() {
        LocalDateTime now = LocalDateTime.now();
        for (String name : List.of("研发部", "销售部", "财务部", "生产部", "人力资源部")) {
            mapper.insertDepartmentIfAbsent(name, "演示数据初始化", now);
        }
        mapper.syncDepartmentsFromEmployees(now);

        Map<String, String> roleNames =
                Map.of(
                        Permissions.ROLE_ADMIN, "系统管理员",
                        Permissions.ROLE_HR, "人事专员",
                        Permissions.ROLE_VIEWER, "只读访客");
        for (Map.Entry<String, java.util.Set<String>> entry :
                Permissions.builtinRolePermissions().entrySet()) {
            String permissionsJson = JsonSupport.toJson(entry.getValue());
            mapper.insertRoleIfAbsent(
                    entry.getKey(),
                    roleNames.getOrDefault(entry.getKey(), entry.getKey()),
                    "内置角色",
                    permissionsJson,
                    now);
            // 内置角色权限始终跟随代码定义，新增权限码才能对旧库生效。
            mapper.updateBuiltinRolePermissions(permissionsJson, entry.getKey());
        }
    }

    /** 首次启动写入一条全局默认审批链，保证工资批次开箱即可提交审批。 */
    private void seedApprovalFlows() {
        LocalDateTime now = LocalDateTime.now();
        mapper.insertApprovalFlowIfAbsent(
                "默认审批链",
                "系统初始化：适用于未单独配置审批链的工资批次",
                now,
                now);
    }

    private static Map<String, PayrollPolicy> demoCityPolicies() {
        PayrollPolicy base = PayrollPolicy.demoPolicy();
        Map<String, PayrollPolicy> policies = new LinkedHashMap<>();
        policies.put(
                "北京",
                base.withSocialBounds(new BigDecimal("7500.00"), new BigDecimal("37500.00")));
        policies.put(
                "上海",
                base.withSocialBounds(new BigDecimal("7384.00"), new BigDecimal("36921.00")));
        policies.put(
                "深圳",
                base.withSocialBounds(new BigDecimal("4492.00"), new BigDecimal("27501.00")));
        policies.put(
                "杭州",
                base.withSocialBounds(new BigDecimal("4812.00"), new BigDecimal("24930.00")));
        policies.put("默认", base);
        return policies;
    }

    private record BigDecimalScore(BigDecimal score, String comment) {
        private BigDecimalScore(String score, String comment) {
            this(new BigDecimal(score), comment);
        }
    }
}
