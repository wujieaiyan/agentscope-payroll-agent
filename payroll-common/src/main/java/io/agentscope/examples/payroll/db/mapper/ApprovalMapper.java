package io.agentscope.examples.payroll.db.mapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 审批链配置、批次审批状态与审批轨迹的读写。 */
public interface ApprovalMapper {

    record FlowRow(
            long flowId,
            String name,
            String scopeType,
            String scopeValue,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            int priority,
            boolean enabled,
            String description,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {}

    record StepRow(
            int stepOrder,
            String name,
            String approverType,
            String approverValue,
            BigDecimal minAmount,
            BigDecimal maxAmount) {}

    record EventRow(
            long eventId,
            long runId,
            String action,
            Long actorId,
            String actorName,
            Long flowId,
            String flowName,
            String comment,
            String snapshotHash,
            Integer stepOrder,
            String stepName,
            LocalDateTime createdAt) {}

    record TaskRow(
            long runId,
            String period,
            String scope,
            BigDecimal totalNet,
            String flowName,
            Long submittedById,
            String submittedByName,
            LocalDateTime submittedAt,
            String workflowStepsJson,
            int currentStep) {}

    /** 插入参数载体：record 不可变，自增主键 {@code flowId} 回填到这里。 */
    final class FlowInsert {

        private final String name;
        private final String scopeType;
        private final String scopeValue;
        private final BigDecimal minAmount;
        private final BigDecimal maxAmount;
        private final int priority;
        private final boolean enabled;
        private final String description;
        private final LocalDateTime createdAt;
        private final LocalDateTime updatedAt;
        private Long flowId;

        public FlowInsert(
                String name,
                String scopeType,
                String scopeValue,
                BigDecimal minAmount,
                BigDecimal maxAmount,
                int priority,
                boolean enabled,
                String description,
                LocalDateTime createdAt,
                LocalDateTime updatedAt) {
            this.name = name;
            this.scopeType = scopeType;
            this.scopeValue = scopeValue;
            this.minAmount = minAmount;
            this.maxAmount = maxAmount;
            this.priority = priority;
            this.enabled = enabled;
            this.description = description;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public String getName() {
            return name;
        }

        public String getScopeType() {
            return scopeType;
        }

        public String getScopeValue() {
            return scopeValue;
        }

        public BigDecimal getMinAmount() {
            return minAmount;
        }

        public BigDecimal getMaxAmount() {
            return maxAmount;
        }

        public int getPriority() {
            return priority;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public String getDescription() {
            return description;
        }

        public LocalDateTime getCreatedAt() {
            return createdAt;
        }

        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }

        public Long getFlowId() {
            return flowId;
        }

        public void setFlowId(Long flowId) {
            this.flowId = flowId;
        }

        public long flowId() {
            return flowId == null ? 0L : flowId;
        }
    }

    List<FlowRow> flows();

    FlowRow findFlow(@Param("flowId") long flowId);

    List<StepRow> steps(@Param("flowId") long flowId);

    void insertFlow(FlowInsert row);

    int updateFlow(
            @Param("flowId") long flowId,
            @Param("name") String name,
            @Param("scopeType") String scopeType,
            @Param("scopeValue") String scopeValue,
            @Param("minAmount") BigDecimal minAmount,
            @Param("maxAmount") BigDecimal maxAmount,
            @Param("priority") int priority,
            @Param("enabled") boolean enabled,
            @Param("description") String description,
            @Param("updatedAt") LocalDateTime updatedAt);

    int deleteFlow(@Param("flowId") long flowId);

    int deleteSteps(@Param("flowId") long flowId);

    int insertStep(
            @Param("flowId") long flowId,
            @Param("stepOrder") int stepOrder,
            @Param("name") String name,
            @Param("approverType") String approverType,
            @Param("approverValue") String approverValue,
            @Param("minAmount") BigDecimal minAmount,
            @Param("maxAmount") BigDecimal maxAmount,
            @Param("createdAt") LocalDateTime createdAt);

    int markSubmitted(
            @Param("runId") long runId,
            @Param("flowId") long flowId,
            @Param("flowName") String flowName,
            @Param("actorId") Long actorId,
            @Param("actorName") String actorName,
            @Param("comment") String comment,
            @Param("snapshotHash") String snapshotHash,
            @Param("stepsJson") String stepsJson,
            @Param("submittedAt") LocalDateTime submittedAt);

    int markApproved(
            @Param("runId") long runId,
            @Param("actorId") Long actorId,
            @Param("actorName") String actorName,
            @Param("comment") String comment,
            @Param("snapshotHash") String snapshotHash,
            @Param("expectedStep") int expectedStep,
            @Param("approvedAt") LocalDateTime approvedAt);

    int advanceStep(
            @Param("runId") long runId,
            @Param("expectedStep") int expectedStep,
            @Param("nextStep") int nextStep,
            @Param("snapshotHash") String snapshotHash);

    int markRejected(
            @Param("runId") long runId,
            @Param("actorId") Long actorId,
            @Param("actorName") String actorName,
            @Param("reason") String reason,
            @Param("rejectedAt") LocalDateTime rejectedAt);

    int insertEvent(
            @Param("runId") long runId,
            @Param("action") String action,
            @Param("actorId") Long actorId,
            @Param("actorName") String actorName,
            @Param("flowId") Long flowId,
            @Param("flowName") String flowName,
            @Param("comment") String comment,
            @Param("snapshotHash") String snapshotHash,
            @Param("stepOrder") Integer stepOrder,
            @Param("stepName") String stepName,
            @Param("createdAt") LocalDateTime createdAt);

    List<EventRow> events(@Param("runId") long runId);

    List<TaskRow> pendingTasks();

    Integer departmentExists(@Param("name") String name);

    Integer existsRole(@Param("code") String code);

    Integer existsUsername(@Param("username") String username);

    /** 已存在生效流程的名称；{@code excludeId} 为空表示新建。 */
    String scopeConflict(
            @Param("scopeType") String scopeType,
            @Param("scopeValue") String scopeValue,
            @Param("excludeId") Long excludeId);
}
