package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper.AttendanceRow;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper.EmployeeRow;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper.PolicyRow;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper.ReviewRow;
import io.agentscope.examples.payroll.db.mapper.PayrollRepositoryMapper.VariablePayRow;
import io.agentscope.examples.payroll.domain.AttendanceSummary;
import io.agentscope.examples.payroll.domain.CityPolicy;
import io.agentscope.examples.payroll.domain.Employee;
import io.agentscope.examples.payroll.domain.EmployeeView;
import io.agentscope.examples.payroll.domain.MonthlyVariablePay;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollPolicy;
import io.agentscope.examples.payroll.domain.PerformanceReview;
import io.agentscope.examples.payroll.repository.PayrollRepository;
import io.agentscope.examples.payroll.service.PayrollPolicyProvider;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;

/**
 * 薪酬主数据仓库，同时承担管理台的员工、考核与城市政策维护。
 *
 * <p>只有 {@code active = TRUE} 的员工参与核算与批量出账；停用员工的历史批次不受影响。
 */
public final class JdbcPayrollRepository implements PayrollRepository, PayrollPolicyProvider {

    private final PayrollRepositoryMapper mapper;

    public JdbcPayrollRepository(PayrollRepositoryMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<Employee> employees() {
        return queryEmployees(true);
    }

    public List<Employee> allEmployees(boolean includeInactive) {
        return queryEmployees(!includeInactive);
    }

    public List<EmployeeView> employeeViews(boolean includeInactive) {
        return call(
                "查询员工失败：",
                () ->
                        mapper.employeeViews(includeInactive).stream()
                                .map(JdbcPayrollRepository::toEmployeeView)
                                .toList());
    }

    public Optional<EmployeeView> findEmployeeView(String employeeId) {
        return call(
                "查询员工失败：",
                () ->
                        Optional.ofNullable(
                                        mapper.findEmployeeView(employeeId.trim().toUpperCase()))
                                .map(JdbcPayrollRepository::toEmployeeView));
    }

    private List<Employee> queryEmployees(boolean activeOnly) {
        return call(
                "查询员工失败：",
                () ->
                        mapper.employees(activeOnly).stream()
                                .map(JdbcPayrollRepository::toEmployee)
                                .toList());
    }

    @Override
    public Optional<Employee> findEmployee(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            return Optional.empty();
        }
        return call(
                "查询员工失败：",
                () ->
                        Optional.ofNullable(
                                        mapper.findActiveEmployee(
                                                employeeId.trim().toUpperCase()))
                                .map(JdbcPayrollRepository::toEmployee));
    }

    @Override
    public Optional<AttendanceSummary> findAttendance(String employeeId, YearMonth period) {
        return call(
                "查询考勤失败：",
                () ->
                        Optional.ofNullable(
                                        mapper.findAttendance(employeeId, period.toString()))
                                .map(JdbcPayrollRepository::toAttendance));
    }

    @Override
    public MonthlyVariablePay findVariablePay(String employeeId, YearMonth period) {
        return call(
                "查询浮动薪酬失败：",
                () -> {
                    VariablePayRow row =
                            mapper.findVariablePay(employeeId, period.toString());
                    return row == null
                            ? MonthlyVariablePay.zero(employeeId, period.toString())
                            : new MonthlyVariablePay(
                                    row.employeeId(),
                                    row.period(),
                                    row.performanceBonus(),
                                    row.otherAllowance());
                });
    }

    @Override
    public BigDecimal performanceCoefficient(String employeeId, YearMonth period) {
        BigDecimal coefficient =
                call(
                        "查询考核系数失败：",
                        () -> mapper.performanceCoefficient(employeeId, period.toString()));
        return coefficient == null ? BigDecimal.ONE : coefficient;
    }

    @Override
    public YearMonth dataThroughPeriod() {
        String max = call("查询考勤就绪月份失败：", mapper::maxAttendancePeriod);
        if (max == null) {
            throw new PayrollException("考勤数据为空，无法核算工资");
        }
        return YearMonth.parse(max);
    }

    /** 城市政策不存在时返回 null，由引擎给出可读错误；未指定城市回落到“默认”。 */
    @Override
    public PayrollPolicy policyFor(String city) {
        String requested = city == null || city.isBlank() ? "默认" : city.trim();
        PayrollPolicy policy = readPolicy(requested);
        if (policy == null && !"默认".equals(requested)) {
            policy = readPolicy("默认");
        }
        return policy;
    }

    private PayrollPolicy readPolicy(String city) {
        String json = call("查询城市政策失败：", () -> mapper.findPolicyJson(city));
        return json == null ? null : JsonSupport.fromJson(json, PayrollPolicy.class);
    }

    public List<CityPolicy> policies() {
        return call(
                "查询城市政策失败：",
                () ->
                        mapper.policies().stream()
                                .map(JdbcPayrollRepository::toCityPolicy)
                                .toList());
    }

    public void savePolicy(CityPolicy cityPolicy) {
        call(
                "保存城市政策失败：",
                () ->
                        mapper.upsertPolicy(
                                cityPolicy.city(),
                                JsonSupport.toJson(cityPolicy.policy()),
                                LocalDateTime.now()));
    }

    public Employee saveEmployee(Employee employee) {
        call(
                "保存员工失败：",
                () ->
                        mapper.upsertEmployee(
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
                                LocalDateTime.now()));
        return employee;
    }

    public void deactivateEmployee(String employeeId) {
        int updated =
                call(
                        "停用员工失败：",
                        () ->
                                mapper.deactivateEmployee(
                                        employeeId.trim().toUpperCase(), LocalDateTime.now()));
        if (updated == 0) {
            throw new PayrollException("员工不存在：" + employeeId);
        }
    }

    public List<PerformanceReview> reviews(String period) {
        String filter = period == null || period.isBlank() ? null : period.trim();
        return call(
                "查询考核失败：",
                () ->
                        mapper.reviews(filter).stream()
                                .map(JdbcPayrollRepository::toReview)
                                .toList());
    }

    public PerformanceReview saveReview(PerformanceReview review) {
        call(
                "保存考核失败：",
                () ->
                        mapper.upsertReview(
                                review.employeeId(),
                                review.period(),
                                review.score(),
                                review.coefficient(),
                                review.comment(),
                                LocalDateTime.now()));
        return review;
    }

    public void deleteReview(String employeeId, String period) {
        call(
                "删除考核失败：",
                () ->
                        mapper.deleteReview(
                                employeeId.trim().toUpperCase(), period.trim()));
    }

    public List<AttendanceSummary> attendanceForPeriod(String period) {
        return call(
                "查询考勤失败：",
                () ->
                        mapper.attendanceForPeriod(period).stream()
                                .map(JdbcPayrollRepository::toAttendance)
                                .toList());
    }

    public AttendanceSummary saveAttendance(AttendanceSummary attendance) {
        call(
                "保存考勤失败：",
                () ->
                        mapper.upsertAttendance(
                                attendance.employeeId(),
                                attendance.period(),
                                attendance.personalLeaveDays(),
                                attendance.sickLeaveDays(),
                                attendance.absentDays(),
                                attendance.weekdayOvertimeHours(),
                                attendance.restDayOvertimeHours(),
                                attendance.holidayOvertimeHours()));
        return attendance;
    }

    private static <T> T call(String message, Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException e) {
            throw new IllegalStateException(message + e.getMessage(), e);
        }
    }

    private static Employee toEmployee(EmployeeRow row) {
        return new Employee(
                row.employeeId(),
                row.name(),
                row.department(),
                row.jobTitle(),
                row.baseSalary(),
                row.positionAllowance(),
                row.housingFundRate(),
                row.socialInsuranceBase(),
                row.specialAdditionalDeduction(),
                row.hireDate(),
                row.bankAccountMasked(),
                row.email(),
                row.city());
    }

    private static EmployeeView toEmployeeView(EmployeeRow row) {
        return new EmployeeView(
                row.employeeId(),
                row.name(),
                row.department(),
                row.jobTitle(),
                row.baseSalary(),
                row.positionAllowance(),
                row.housingFundRate(),
                row.socialInsuranceBase(),
                row.specialAdditionalDeduction(),
                row.hireDate(),
                row.bankAccountMasked(),
                row.email(),
                row.city(),
                row.active(),
                format(row.updatedAt()));
    }

    private static AttendanceSummary toAttendance(AttendanceRow row) {
        return new AttendanceSummary(
                row.employeeId(),
                row.period(),
                row.personalLeaveDays(),
                row.sickLeaveDays(),
                row.absentDays(),
                row.weekdayOvertimeHours(),
                row.restDayOvertimeHours(),
                row.holidayOvertimeHours());
    }

    private static PerformanceReview toReview(ReviewRow row) {
        return new PerformanceReview(
                row.employeeId(),
                row.period(),
                row.score(),
                row.coefficient(),
                row.reviewComment());
    }

    private static CityPolicy toCityPolicy(PolicyRow row) {
        return new CityPolicy(
                row.city(),
                JsonSupport.fromJson(row.policyJson(), PayrollPolicy.class),
                format(row.updatedAt()));
    }

    private static String format(LocalDateTime value) {
        return value == null
                ? ""
                : value.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }
}
