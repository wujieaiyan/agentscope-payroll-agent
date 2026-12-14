package io.agentscope.examples.payroll.db.mapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 员工档案、考勤、浮动薪酬、考核与城市政策的读写。
 *
 * <p>{@code policy_json} 的序列化/反序列化留在仓储层；这里只读写列。
 */
public interface PayrollRepositoryMapper {

    record EmployeeRow(
            String employeeId,
            String name,
            String department,
            String jobTitle,
            BigDecimal baseSalary,
            BigDecimal positionAllowance,
            BigDecimal housingFundRate,
            BigDecimal socialInsuranceBase,
            BigDecimal specialAdditionalDeduction,
            LocalDate hireDate,
            String bankAccountMasked,
            String email,
            String city,
            boolean active,
            LocalDateTime updatedAt) {}

    record AttendanceRow(
            String employeeId,
            String period,
            BigDecimal personalLeaveDays,
            BigDecimal sickLeaveDays,
            BigDecimal absentDays,
            BigDecimal weekdayOvertimeHours,
            BigDecimal restDayOvertimeHours,
            BigDecimal holidayOvertimeHours) {}

    record VariablePayRow(
            String employeeId,
            String period,
            BigDecimal performanceBonus,
            BigDecimal otherAllowance) {}

    record ReviewRow(
            String employeeId,
            String period,
            BigDecimal score,
            BigDecimal coefficient,
            String reviewComment) {}

    record PolicyRow(String city, String policyJson, LocalDateTime updatedAt) {}

    List<EmployeeRow> employees(@Param("activeOnly") boolean activeOnly);

    List<EmployeeRow> employeeViews(@Param("includeInactive") boolean includeInactive);

    EmployeeRow findEmployeeView(@Param("employeeId") String employeeId);

    EmployeeRow findActiveEmployee(@Param("employeeId") String employeeId);

    AttendanceRow findAttendance(
            @Param("employeeId") String employeeId, @Param("period") String period);

    VariablePayRow findVariablePay(
            @Param("employeeId") String employeeId, @Param("period") String period);

    BigDecimal performanceCoefficient(
            @Param("employeeId") String employeeId, @Param("period") String period);

    String maxAttendancePeriod();

    String findPolicyJson(@Param("city") String city);

    List<PolicyRow> policies();

    int upsertPolicy(
            @Param("city") String city,
            @Param("policyJson") String policyJson,
            @Param("now") LocalDateTime now);

    int upsertEmployee(
            @Param("employeeId") String employeeId,
            @Param("name") String name,
            @Param("department") String department,
            @Param("jobTitle") String jobTitle,
            @Param("baseSalary") BigDecimal baseSalary,
            @Param("positionAllowance") BigDecimal positionAllowance,
            @Param("housingFundRate") BigDecimal housingFundRate,
            @Param("socialInsuranceBase") BigDecimal socialInsuranceBase,
            @Param("specialAdditionalDeduction") BigDecimal specialAdditionalDeduction,
            @Param("hireDate") LocalDate hireDate,
            @Param("bankAccountMasked") String bankAccountMasked,
            @Param("email") String email,
            @Param("city") String city,
            @Param("now") LocalDateTime now);

    int deactivateEmployee(
            @Param("employeeId") String employeeId, @Param("now") LocalDateTime now);

    List<ReviewRow> reviews(@Param("period") String period);

    int upsertReview(
            @Param("employeeId") String employeeId,
            @Param("period") String period,
            @Param("score") BigDecimal score,
            @Param("coefficient") BigDecimal coefficient,
            @Param("reviewComment") String reviewComment,
            @Param("now") LocalDateTime now);

    int deleteReview(
            @Param("employeeId") String employeeId, @Param("period") String period);

    List<AttendanceRow> attendanceForPeriod(@Param("period") String period);

    int upsertAttendance(
            @Param("employeeId") String employeeId,
            @Param("period") String period,
            @Param("personalLeaveDays") BigDecimal personalLeaveDays,
            @Param("sickLeaveDays") BigDecimal sickLeaveDays,
            @Param("absentDays") BigDecimal absentDays,
            @Param("weekdayOvertimeHours") BigDecimal weekdayOvertimeHours,
            @Param("restDayOvertimeHours") BigDecimal restDayOvertimeHours,
            @Param("holidayOvertimeHours") BigDecimal holidayOvertimeHours);
}
