package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper.EventRow;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper.FlowInsert;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper.FlowRow;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper.StepRow;
import io.agentscope.examples.payroll.db.mapper.ApprovalMapper.TaskRow;
import io.agentscope.examples.payroll.domain.ApprovalFlow;
import io.agentscope.examples.payroll.domain.ApprovalStep;
import io.agentscope.examples.payroll.domain.ApprovalTask;
import io.agentscope.examples.payroll.domain.PayrollApprovalEvent;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.support.JsonSupport;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 审批链配置、批次审批状态与审批轨迹的持久化。 */
public class JdbcApprovalStore {

    private static final int MAX_PRIORITY = 1000;

    private final ApprovalMapper mapper;

    public JdbcApprovalStore(ApprovalMapper mapper) {
        this.mapper = mapper;
    }

    public List<ApprovalFlow> flows() {
        try {
            return mapper.flows().stream()
                    .map(row -> toFlow(row, steps(row.flowId())))
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询审批链失败：" + e.getMessage(), e);
        }
    }

    public Optional<ApprovalFlow> findFlow(long flowId) {
        try {
            FlowRow row = mapper.findFlow(flowId);
            return row == null ? Optional.empty() : Optional.of(toFlow(row, steps(flowId)));
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询审批链失败：" + e.getMessage(), e);
        }
    }

    private List<ApprovalStep> steps(long flowId) {
        try {
            return mapper.steps(flowId).stream().map(JdbcApprovalStore::toStep).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询审批节点失败：" + e.getMessage(), e);
        }
    }

    /** 部门专属流程优先，其次按优先级从高到低，最后按创建顺序。 */
    public Optional<ApprovalFlow> selectFlow(String scope, BigDecimal amount) {
        return flows().stream()
                .filter(ApprovalFlow::enabled)
                .filter(flow -> flow.covers(scope, amount))
                .sorted(
                        Comparator.comparing((ApprovalFlow flow) -> !flow.isDepartmentScoped())
                                .thenComparing(
                                        Comparator.comparingInt(ApprovalFlow::priority).reversed())
                                .thenComparingLong(ApprovalFlow::flowId))
                .findFirst();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApprovalFlow createFlow(FlowDraft draft) {
        FlowDraft normalized = validate(draft);
        List<ApprovalStep> steps = validateSteps(normalized.steps());
        if (normalized.enabled()) {
            requireScopeAvailable(normalized.scopeType(), normalized.scopeValue(), null);
        }
        long flowId;
        try {
            LocalDateTime now = LocalDateTime.now();
            FlowInsert insert =
                    new FlowInsert(
                            normalized.name(),
                            normalized.scopeType(),
                            normalized.scopeValue(),
                            normalized.minAmount(),
                            normalized.maxAmount(),
                            normalized.priority(),
                            normalized.enabled(),
                            normalized.description(),
                            now,
                            now);
            mapper.insertFlow(insert);
            flowId = insert.flowId();
            replaceSteps(flowId, steps, now);
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建审批链失败：" + e.getMessage(), e);
        }
        return findFlow(flowId).orElseThrow(() -> new IllegalStateException("审批链保存后无法读取"));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApprovalFlow updateFlow(long flowId, FlowDraft draft) {
        findFlow(flowId).orElseThrow(() -> new PayrollException("审批链不存在：" + flowId));
        FlowDraft normalized = validate(draft);
        List<ApprovalStep> steps = validateSteps(normalized.steps());
        if (normalized.enabled()) {
            requireScopeAvailable(normalized.scopeType(), normalized.scopeValue(), flowId);
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            mapper.updateFlow(
                    flowId,
                    normalized.name(),
                    normalized.scopeType(),
                    normalized.scopeValue(),
                    normalized.minAmount(),
                    normalized.maxAmount(),
                    normalized.priority(),
                    normalized.enabled(),
                    normalized.description(),
                    now);
            replaceSteps(flowId, steps, now);
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新审批链失败：" + e.getMessage(), e);
        }
        return findFlow(flowId).orElseThrow();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteFlow(long flowId) {
        try {
            mapper.deleteSteps(flowId);
            if (mapper.deleteFlow(flowId) == 0) {
                throw new PayrollException("审批链不存在：" + flowId);
            }
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除审批链失败：" + e.getMessage(), e);
        }
    }

    private void replaceSteps(long flowId, List<ApprovalStep> steps, LocalDateTime now) {
        mapper.deleteSteps(flowId);
        for (ApprovalStep step : steps) {
            mapper.insertStep(
                    flowId,
                    step.order(),
                    step.name(),
                    step.approverType(),
                    step.approverValue(),
                    step.minAmount(),
                    step.maxAmount(),
                    now);
        }
    }

    public boolean markSubmitted(
            long runId,
            ApprovalFlow flow,
            Long actorId,
            String actorName,
            String comment,
            String snapshotHash,
            List<ApprovalStep> steps) {
        try {
            return mapper.markSubmitted(
                            runId,
                            flow.flowId(),
                            flow.name(),
                            actorId,
                            actorName,
                            comment,
                            snapshotHash,
                            JsonSupport.toJson(steps),
                            LocalDateTime.now())
                    == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("提交审批失败：" + e.getMessage(), e);
        }
    }

    public boolean markApproved(
            long runId,
            Long actorId,
            String actorName,
            String comment,
            String snapshotHash,
            int expectedStep) {
        try {
            return mapper.markApproved(
                            runId,
                            actorId,
                            actorName,
                            comment,
                            snapshotHash,
                            expectedStep,
                            LocalDateTime.now())
                    == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("审批批次失败：" + e.getMessage(), e);
        }
    }

    /** 推进到下一节点；expectedStep 用于防止并发重复审批。 */
    public boolean advanceStep(long runId, int expectedStep, int nextStep, String snapshotHash) {
        try {
            return mapper.advanceStep(runId, expectedStep, nextStep, snapshotHash) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("推进审批节点失败：" + e.getMessage(), e);
        }
    }

    public boolean markRejected(long runId, Long actorId, String actorName, String reason) {
        try {
            return mapper.markRejected(runId, actorId, actorName, reason, LocalDateTime.now()) == 1;
        } catch (DataAccessException e) {
            throw new IllegalStateException("驳回批次失败：" + e.getMessage(), e);
        }
    }

    public void recordEvent(
            long runId,
            String action,
            Long actorId,
            String actorName,
            ApprovalFlow flow,
            String comment,
            String snapshotHash) {
        recordEvent(runId, action, actorId, actorName, flow, comment, snapshotHash, null, null);
    }

    public void recordEvent(
            long runId,
            String action,
            Long actorId,
            String actorName,
            ApprovalFlow flow,
            String comment,
            String snapshotHash,
            Integer stepOrder,
            String stepName) {
        try {
            mapper.insertEvent(
                    runId,
                    action,
                    actorId,
                    actorName,
                    flow == null ? null : flow.flowId(),
                    flow == null ? null : flow.name(),
                    comment,
                    snapshotHash,
                    stepOrder,
                    stepName,
                    LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("记录审批轨迹失败：" + e.getMessage(), e);
        }
    }

    public List<PayrollApprovalEvent> events(long runId) {
        try {
            List<PayrollApprovalEvent> events = new ArrayList<>();
            for (EventRow row : mapper.events(runId)) {
                events.add(
                        new PayrollApprovalEvent(
                                row.eventId(),
                                row.runId(),
                                row.action(),
                                row.actorId(),
                                row.actorName(),
                                row.flowId(),
                                row.flowName(),
                                row.comment(),
                                row.snapshotHash(),
                                row.stepOrder(),
                                row.stepName(),
                                row.createdAt()));
            }
            return List.copyOf(events);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询审批轨迹失败：" + e.getMessage(), e);
        }
    }

    /** 所有停在审批中的批次及其当前节点；按提交时间排序，由服务层按当前用户过滤。 */
    public List<ApprovalTask> pendingTasks() {
        try {
            List<ApprovalTask> tasks = new ArrayList<>();
            for (TaskRow row : mapper.pendingTasks()) {
                List<ApprovalStep> steps = parseSteps(row.workflowStepsJson());
                if (steps.isEmpty()) {
                    steps = List.of(ApprovalStep.permissionFallback());
                }
                int current = Math.max(0, Math.min(row.currentStep(), steps.size() - 1));
                tasks.add(
                        new ApprovalTask(
                                row.runId(),
                                row.period(),
                                row.scope(),
                                row.totalNet(),
                                row.flowName(),
                                row.submittedById(),
                                row.submittedByName(),
                                row.submittedAt(),
                                current,
                                steps.size(),
                                steps.get(current)));
            }
            return List.copyOf(tasks);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询审批待办失败：" + e.getMessage(), e);
        }
    }

    public boolean departmentExists(String name) {
        try {
            return mapper.departmentExists(name) != null;
        } catch (DataAccessException e) {
            throw new IllegalStateException("校验部门失败：" + e.getMessage(), e);
        }
    }

    private boolean existsRole(String code) {
        try {
            return mapper.existsRole(code) != null;
        } catch (DataAccessException e) {
            throw new IllegalStateException("校验审批人失败：" + e.getMessage(), e);
        }
    }

    private boolean existsUsername(String username) {
        try {
            return mapper.existsUsername(username) != null;
        } catch (DataAccessException e) {
            throw new IllegalStateException("校验审批人失败：" + e.getMessage(), e);
        }
    }

    private void requireScopeAvailable(String scopeType, String scopeValue, Long excludeId) {
        try {
            String existing = mapper.scopeConflict(scopeType, scopeValue, excludeId);
            if (existing != null) {
                throw new PayrollException("该范围已存在生效审批链：" + existing);
            }
        } catch (DataAccessException e) {
            throw new IllegalStateException("校验审批链范围失败：" + e.getMessage(), e);
        }
    }

    private FlowDraft validate(FlowDraft draft) {
        if (draft == null) {
            throw new PayrollException("请填写审批链信息");
        }
        String name = requireText(draft.name(), "审批链名称", 64);
        String scopeType = normalizeScopeType(draft.scopeType());
        String scopeValue;
        if (ApprovalFlow.GLOBAL.equals(scopeType)) {
            scopeValue = "*";
        } else {
            scopeValue = requireText(draft.scopeValue(), "适用部门", 64);
            if (!departmentExists(scopeValue)) {
                throw new PayrollException("部门不存在：" + scopeValue);
            }
        }
        BigDecimal minAmount =
                draft.minAmount() == null
                        ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
                        : draft.minAmount().setScale(2, RoundingMode.HALF_UP);
        if (minAmount.signum() < 0) {
            throw new PayrollException("金额下限不能为负数");
        }
        BigDecimal maxAmount =
                draft.maxAmount() == null
                        ? null
                        : draft.maxAmount().setScale(2, RoundingMode.HALF_UP);
        if (maxAmount != null && maxAmount.compareTo(minAmount) < 0) {
            throw new PayrollException("金额上限不能小于下限");
        }
        int priority = draft.priority();
        if (priority < 0 || priority > MAX_PRIORITY) {
            throw new PayrollException("优先级需在 0-" + MAX_PRIORITY + " 之间");
        }
        String description = draft.description() == null ? "" : draft.description().trim();
        if (description.length() > 200) {
            throw new PayrollException("说明不能超过 200 个字符");
        }
        return new FlowDraft(
                name,
                scopeType,
                scopeValue,
                minAmount,
                maxAmount,
                priority,
                draft.enabled(),
                description,
                draft.steps());
    }

    private List<ApprovalStep> validateSteps(List<StepDraft> drafts) {
        if (drafts == null || drafts.isEmpty()) {
            return List.of();
        }
        if (drafts.size() > 10) {
            throw new PayrollException("审批节点不能超过 10 个");
        }
        List<ApprovalStep> steps = new ArrayList<>();
        int order = 1;
        for (StepDraft draft : drafts) {
            String name = requireText(draft.name(), "节点名称", 64);
            String type = normalizeApproverType(draft.approverType());
            String value = requireText(draft.approverValue(), "审批人", 64);
            if (ApprovalStep.ROLE.equals(type) && !existsRole(value)) {
                throw new PayrollException("审批角色不存在：" + value);
            }
            if (ApprovalStep.USER.equals(type) && !existsUsername(value)) {
                throw new PayrollException("审批用户不存在：" + value);
            }
            BigDecimal min =
                    draft.minAmount() == null
                            ? null
                            : draft.minAmount().setScale(2, RoundingMode.HALF_UP);
            if (min != null && min.signum() < 0) {
                throw new PayrollException("节点金额下限不能为负数");
            }
            BigDecimal max =
                    draft.maxAmount() == null
                            ? null
                            : draft.maxAmount().setScale(2, RoundingMode.HALF_UP);
            if (max != null && min != null && max.compareTo(min) < 0) {
                throw new PayrollException("节点金额上限不能小于下限");
            }
            steps.add(new ApprovalStep(order++, name, type, value, min, max));
        }
        return List.copyOf(steps);
    }

    private static String normalizeApproverType(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!ApprovalStep.ROLE.equals(value) && !ApprovalStep.USER.equals(value)) {
            throw new PayrollException("审批人类型需为 ROLE 或 USER");
        }
        return value;
    }

    private static String normalizeScopeType(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!ApprovalFlow.GLOBAL.equals(value) && !ApprovalFlow.DEPARTMENT.equals(value)) {
            throw new PayrollException("适用范围需为 GLOBAL 或 DEPARTMENT");
        }
        return value;
    }

    private static String requireText(String value, String label, int max) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            throw new PayrollException(label + "不能为空");
        }
        if (text.length() > max) {
            throw new PayrollException(label + "不能超过 " + max + " 个字符");
        }
        return text;
    }

    private static ApprovalStep toStep(StepRow row) {
        return new ApprovalStep(
                row.stepOrder(),
                row.name(),
                row.approverType(),
                row.approverValue(),
                row.minAmount(),
                row.maxAmount());
    }

    private static ApprovalFlow toFlow(FlowRow row, List<ApprovalStep> steps) {
        return new ApprovalFlow(
                row.flowId(),
                row.name(),
                row.scopeType(),
                row.scopeValue(),
                row.minAmount(),
                row.maxAmount(),
                row.priority(),
                row.enabled(),
                row.description(),
                steps,
                row.createdAt(),
                row.updatedAt());
    }

    public static List<ApprovalStep> parseSteps(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return JsonSupport.fromJson(json, new TypeReference<List<ApprovalStep>>() {});
    }

    /** 审批链创建/更新输入；enabled 为 null 时按启用处理。 */
    public record FlowDraft(
            String name,
            String scopeType,
            String scopeValue,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            int priority,
            boolean enabled,
            String description,
            List<StepDraft> steps) {

        public FlowDraft(
                String name,
                String scopeType,
                String scopeValue,
                BigDecimal minAmount,
                BigDecimal maxAmount,
                int priority,
                boolean enabled,
                String description) {
            this(name, scopeType, scopeValue, minAmount, maxAmount, priority, enabled, description,
                    List.of());
        }

        public FlowDraft {
            steps = steps == null ? List.of() : List.copyOf(steps);
        }
    }

    /** 审批节点输入；顺序以数组下标为准。 */
    public record StepDraft(
            String name,
            String approverType,
            String approverValue,
            BigDecimal minAmount,
            BigDecimal maxAmount) {
    }
}
