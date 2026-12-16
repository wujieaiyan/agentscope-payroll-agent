package io.agentscope.examples.payroll.db.mapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Param;

/**
 * 首次启动演示数据种子（M7）：原 {@code PayrollDatabase} 内联种子 SQL 迁入 Mapper。
 */
public interface DemoDataSeederMapper {

    int insertCityPolicyIfAbsent(
            @Param("city") String city,
            @Param("policyJson") String policyJson,
            @Param("updatedAt") LocalDateTime updatedAt);

    int countEmployees();

    int insertEmployee(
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
            @Param("updatedAt") LocalDateTime updatedAt);

    int insertAttendance(
            @Param("employeeId") String employeeId,
            @Param("period") String period,
            @Param("personalLeaveDays") BigDecimal personalLeaveDays,
            @Param("sickLeaveDays") BigDecimal sickLeaveDays,
            @Param("absentDays") BigDecimal absentDays,
            @Param("weekdayOvertimeHours") BigDecimal weekdayOvertimeHours,
            @Param("restDayOvertimeHours") BigDecimal restDayOvertimeHours,
            @Param("holidayOvertimeHours") BigDecimal holidayOvertimeHours);

    int insertVariablePay(
            @Param("employeeId") String employeeId,
            @Param("period") String period,
            @Param("performanceBonus") BigDecimal performanceBonus,
            @Param("otherAllowance") BigDecimal otherAllowance);

    int countPerformanceReviews();

    String maxAttendancePeriod();

    int upsertPerformanceReview(
            @Param("employeeId") String employeeId,
            @Param("period") String period,
            @Param("score") BigDecimal score,
            @Param("reviewComment") String reviewComment,
            @Param("updatedAt") LocalDateTime updatedAt);

    int insertDepartmentIfAbsent(
            @Param("name") String name,
            @Param("description") String description,
            @Param("createdAt") LocalDateTime createdAt);

    int syncDepartmentsFromEmployees(@Param("createdAt") LocalDateTime createdAt);

    int insertRoleIfAbsent(
            @Param("code") String code,
            @Param("name") String name,
            @Param("description") String description,
            @Param("permissionsJson") String permissionsJson,
            @Param("createdAt") LocalDateTime createdAt);

    int updateBuiltinRolePermissions(
            @Param("permissionsJson") String permissionsJson, @Param("code") String code);

    int insertApprovalFlowIfAbsent(
            @Param("name") String name,
            @Param("description") String description,
            @Param("createdAt") LocalDateTime createdAt,
            @Param("updatedAt") LocalDateTime updatedAt);
}
