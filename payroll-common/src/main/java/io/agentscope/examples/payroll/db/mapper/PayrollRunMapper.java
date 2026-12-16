package io.agentscope.examples.payroll.db.mapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 工资批次、明细、失败清单与邮件投递的读写；批次行内含审批快照列。 */
public interface PayrollRunMapper {

    record RunRow(
            long runId,
            String period,
            String scope,
            String status,
            int employeeCount,
            BigDecimal totalGross,
            BigDecimal totalDeductions,
            BigDecimal totalNet,
            BigDecimal totalEmployerCost,
            String excelPath,
            LocalDateTime createdAt,
            LocalDateTime finalizedAt,
            Long approvalFlowId,
            String approvalFlowName,
            Long submittedById,
            String submittedByName,
            LocalDateTime submittedAt,
            String submitComment,
            Long approvedById,
            String approvedByName,
            LocalDateTime approvedAt,
            String approvalComment,
            Long rejectedById,
            String rejectedByName,
            LocalDateTime rejectedAt,
            String rejectionReason,
            String snapshotHash,
            String workflowStepsJson,
            int currentStep) {}

    record DetailRow(
            String employeeId,
            String employeeName,
            String department,
            String city,
            String email,
            String adjustmentJson,
            String resultJson,
            String emailStatus,
            String emailReason) {}

    record FailureRow(String employeeId, String message) {}

    record SendClaimRow(String status, String sendToken, LocalDateTime sendStartedAt) {}

    /** 插入参数载体：record 不可变，自增主键 {@code runId} 回填到这里。 */
    final class RunInsert {

        private final String period;
        private final String scope;
        private final int employeeCount;
        private final BigDecimal totalGross;
        private final BigDecimal totalDeductions;
        private final BigDecimal totalNet;
        private final BigDecimal totalEmployerCost;
        private final LocalDateTime createdAt;
        private Long runId;

        public RunInsert(
                String period,
                String scope,
                int employeeCount,
                BigDecimal totalGross,
                BigDecimal totalDeductions,
                BigDecimal totalNet,
                BigDecimal totalEmployerCost,
                LocalDateTime createdAt) {
            this.period = period;
            this.scope = scope;
            this.employeeCount = employeeCount;
            this.totalGross = totalGross;
            this.totalDeductions = totalDeductions;
            this.totalNet = totalNet;
            this.totalEmployerCost = totalEmployerCost;
            this.createdAt = createdAt;
        }

        public String getPeriod() {
            return period;
        }

        public String getScope() {
            return scope;
        }

        public int getEmployeeCount() {
            return employeeCount;
        }

        public BigDecimal getTotalGross() {
            return totalGross;
        }

        public BigDecimal getTotalDeductions() {
            return totalDeductions;
        }

        public BigDecimal getTotalNet() {
            return totalNet;
        }

        public BigDecimal getTotalEmployerCost() {
            return totalEmployerCost;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public Long getRunId() {
            return runId;
        }

        public void setRunId(Long runId) {
            this.runId = runId;
        }

        public long runId() {
            return runId == null ? 0L : runId;
        }
    }

    void insertRun(RunInsert row);

    int insertDetail(
            @Param("runId") long runId,
            @Param("employeeId") String employeeId,
            @Param("employeeName") String employeeName,
            @Param("department") String department,
            @Param("city") String city,
            @Param("email") String email,
            @Param("adjustmentJson") String adjustmentJson,
            @Param("resultJson") String resultJson,
            @Param("emailStatus") String emailStatus,
            @Param("emailReason") String emailReason);

    int insertFailure(
            @Param("runId") long runId,
            @Param("employeeId") String employeeId,
            @Param("message") String message);

    RunRow findRun(@Param("runId") long runId);

    List<RunRow> runs();

    List<DetailRow> items(@Param("runId") long runId);

    List<FailureRow> failures(@Param("runId") long runId);

    int markFinalized(
            @Param("runId") long runId,
            @Param("excelPath") String excelPath,
            @Param("finalizedAt") LocalDateTime finalizedAt);

    int updateResult(
            @Param("runId") long runId,
            @Param("employeeId") String employeeId,
            @Param("resultJson") String resultJson);

    int updateExcelPath(
            @Param("runId") long runId, @Param("excelPath") String excelPath);

    int markStatus(@Param("runId") long runId, @Param("status") String status);

    int claimSend(
            @Param("runId") long runId,
            @Param("token") String token,
            @Param("startedAt") LocalDateTime startedAt);

    int resumeSend(
            @Param("runId") long runId,
            @Param("token") String token,
            @Param("startedAt") LocalDateTime startedAt,
            @Param("cutoff") LocalDateTime cutoff);

    SendClaimRow sendClaim(@Param("runId") long runId);

    int updateEmailStatus(
            @Param("runId") long runId,
            @Param("employeeId") String employeeId,
            @Param("status") String status,
            @Param("reason") String reason);

    int insertEmailDelivery(
            @Param("runId") long runId,
            @Param("employeeId") String employeeId,
            @Param("email") String email,
            @Param("status") String status,
            @Param("reason") String reason,
            @Param("createdAt") LocalDateTime createdAt);
}
