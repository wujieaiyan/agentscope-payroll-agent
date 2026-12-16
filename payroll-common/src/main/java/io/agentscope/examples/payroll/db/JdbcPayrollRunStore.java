package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper.DetailRow;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper.FailureRow;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper.RunInsert;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper.RunRow;
import io.agentscope.examples.payroll.db.mapper.PayrollRunMapper.SendClaimRow;
import io.agentscope.examples.payroll.domain.PayrollAdjustment;
import io.agentscope.examples.payroll.domain.PayrollApproval;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollEmailResult;
import io.agentscope.examples.payroll.domain.PayrollResult;
import io.agentscope.examples.payroll.domain.PayrollRun;
import io.agentscope.examples.payroll.domain.PayrollRunFailure;
import io.agentscope.examples.payroll.domain.PayrollRunItem;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 工资批次、明细与邮件投递的持久化。金额与结果 JSON 一旦入库即作为审计事实保存。 */
public class JdbcPayrollRunStore {

    /** 发送认领快照：判定并发请求是重复、进行中还是可续发。 */
    public record SendClaim(String status, String sendToken, LocalDateTime sendStartedAt) {}

    private final PayrollRunMapper mapper;

    public JdbcPayrollRunStore(PayrollRunMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PayrollRun createDraft(
            String period,
            String scope,
            List<PayrollRunItem> items,
            List<PayrollRunFailure> failures) {
        BigDecimal totalGross = sum(items, PayrollResult::grossPay);
        BigDecimal totalDeductions = sum(items, PayrollResult::totalDeductions);
        BigDecimal totalNet = sum(items, PayrollResult::netPay);
        BigDecimal totalEmployerCost = sum(items, PayrollResult::employerCost);
        RunInsert insert =
                new RunInsert(
                        period,
                        scope,
                        items.size(),
                        totalGross,
                        totalDeductions,
                        totalNet,
                        totalEmployerCost,
                        LocalDateTime.now());
        try {
            mapper.insertRun(insert);
            long runId = insert.runId();
            for (PayrollRunItem item : items) {
                String adjustmentJson =
                        item.adjustment() == null || item.adjustment().isEmpty()
                                ? null
                                : JsonSupport.toJson(item.adjustment());
                mapper.insertDetail(
                        runId,
                        item.employeeId(),
                        item.employeeName(),
                        item.department(),
                        item.city(),
                        item.email(),
                        adjustmentJson,
                        JsonSupport.toJson(item.payroll()),
                        item.emailStatus(),
                        item.emailReason());
            }
            for (PayrollRunFailure failure : failures) {
                mapper.insertFailure(runId, failure.employeeId(), failure.message());
            }
            RunRow row = mapper.findRun(runId);
            if (row == null) {
                throw new IllegalStateException("批次写入后无法读取");
            }
            return toRun(row);
        } catch (DataAccessException e) {
            throw new IllegalStateException("写入工资批次失败：" + e.getMessage(), e);
        }
    }

    public Optional<PayrollRun> findRun(long runId) {
        try {
            return Optional.ofNullable(mapper.findRun(runId)).map(JdbcPayrollRunStore::toRun);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询工资批次失败：" + e.getMessage(), e);
        }
    }

    public List<PayrollRun> runs() {
        try {
            return mapper.runs().stream().map(JdbcPayrollRunStore::toRun).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询工资批次失败：" + e.getMessage(), e);
        }
    }

    public List<PayrollRunItem> items(long runId) {
        try {
            return mapper.items(runId).stream().map(JdbcPayrollRunStore::toItem).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询批次明细失败：" + e.getMessage(), e);
        }
    }

    public List<PayrollRunFailure> failures(long runId) {
        try {
            return mapper.failures(runId).stream()
                    .map(row -> new PayrollRunFailure(row.employeeId(), row.message()))
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询批次失败清单失败：" + e.getMessage(), e);
        }
    }

    /**
     * 出账原子提交：明细重算结果与状态置 FINALIZED 在同一事务内，CAS 失败即整体回滚。
     *
     * <p>Excel 文件由服务层在事务外生成，这里只登记路径，避免事务内出现文件 IO。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void finalizeResults(
            long runId, List<PayrollResult> recalculated, String excelPath) {
        try {
            for (PayrollResult result : recalculated) {
                mapper.updateResult(runId, result.employeeId(), JsonSupport.toJson(result));
            }
            if (mapper.markFinalized(runId, excelPath, LocalDateTime.now()) != 1) {
                throw new PayrollConflictException("批次状态已变化，请刷新后重试");
            }
        } catch (DataAccessException e) {
            throw new IllegalStateException("出账提交失败：" + e.getMessage(), e);
        }
    }

    public boolean markFinalized(long runId, String excelPath) {
        try {
            return mapper.markFinalized(runId, excelPath, LocalDateTime.now()) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新批次状态失败：" + e.getMessage(), e);
        }
    }

    public void updateResult(long runId, PayrollResult result) {
        try {
            mapper.updateResult(runId, result.employeeId(), JsonSupport.toJson(result));
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新批次明细失败：" + e.getMessage(), e);
        }
    }

    public void updateExcelPath(long runId, String excelPath) {
        try {
            mapper.updateExcelPath(runId, excelPath);
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新 Excel 路径失败：" + e.getMessage(), e);
        }
    }

    public void markStatus(long runId, String status) {
        try {
            mapper.markStatus(runId, status);
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新批次状态失败：" + e.getMessage(), e);
        }
    }

    /** 单条 CAS 认领发送资格：仅 FINALIZED 且尚未被认领的批次可成功。 */
    public boolean claimSend(long runId, String token) {
        try {
            return mapper.claimSend(runId, token, LocalDateTime.now()) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("认领发送失败：" + e.getMessage(), e);
        }
    }

    /** 超时续发：仅允许同一令牌且开始时间早于 cutoff 的认领刷新开始时间。 */
    public boolean resumeSend(long runId, String token, LocalDateTime cutoff) {
        try {
            return mapper.resumeSend(runId, token, LocalDateTime.now(), cutoff) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("续发认领失败：" + e.getMessage(), e);
        }
    }

    public Optional<SendClaim> sendClaim(long runId) {
        try {
            SendClaimRow row = mapper.sendClaim(runId);
            return row == null
                    ? Optional.empty()
                    : Optional.of(
                            new SendClaim(row.status(), row.sendToken(), row.sendStartedAt()));
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询发送认领失败：" + e.getMessage(), e);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void recordEmailResults(long runId, List<PayrollEmailResult> results) {
        LocalDateTime now = LocalDateTime.now();
        try {
            for (PayrollEmailResult result : results) {
                mapper.updateEmailStatus(runId, result.employeeId(), result.status(), result.reason());
                mapper.insertEmailDelivery(
                        runId, result.employeeId(), result.email(), result.status(), result.reason(), now);
            }
        } catch (DataAccessException e) {
            throw new IllegalStateException("记录邮件发送结果失败：" + e.getMessage(), e);
        }
    }

    private static PayrollRunItem toItem(DetailRow row) {
        String adjustmentJson = row.adjustmentJson();
        return new PayrollRunItem(
                row.employeeId(),
                row.employeeName(),
                row.department(),
                row.city(),
                row.email(),
                adjustmentJson == null
                        ? null
                        : JsonSupport.fromJson(adjustmentJson, PayrollAdjustment.class),
                JsonSupport.fromJson(row.resultJson(), PayrollResult.class),
                row.emailStatus(),
                row.emailReason());
    }

    private static PayrollRun toRun(RunRow row) {
        return new PayrollRun(
                row.runId(),
                row.period(),
                row.scope(),
                row.status(),
                row.employeeCount(),
                row.totalGross(),
                row.totalDeductions(),
                row.totalNet(),
                row.totalEmployerCost(),
                row.excelPath(),
                row.createdAt(),
                row.finalizedAt(),
                new PayrollApproval(
                        row.approvalFlowId(),
                        row.approvalFlowName(),
                        row.submittedById(),
                        row.submittedByName(),
                        row.submittedAt(),
                        row.submitComment(),
                        row.approvedById(),
                        row.approvedByName(),
                        row.approvedAt(),
                        row.approvalComment(),
                        row.rejectedById(),
                        row.rejectedByName(),
                        row.rejectedAt(),
                        row.rejectionReason(),
                        row.snapshotHash(),
                        JdbcApprovalStore.parseSteps(row.workflowStepsJson()),
                        row.currentStep()));
    }

    private static BigDecimal sum(
            List<PayrollRunItem> items, Function<PayrollResult, BigDecimal> extractor) {
        BigDecimal total = BigDecimal.ZERO;
        for (PayrollRunItem item : items) {
            total = total.add(extractor.apply(item.payroll()));
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }
}
