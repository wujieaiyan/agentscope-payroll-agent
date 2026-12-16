package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code dev_approval_batches} 的单语句读写；审批条目以 JSON 文本进出，由 store 负责序列化。
 *
 * <p>{@code decide} 带 {@code status = 'pending'} 条件，返回 0 表示该批次已被其他请求决策。
 */
public interface DevApprovalMapper {

    record BatchRow(
            String batchId,
            String planId,
            String summary,
            String status,
            String itemsJson,
            String decidedBy,
            String note,
            LocalDateTime createdAt,
            LocalDateTime decidedAt) {}

    int create(
            @Param("batchId") String batchId,
            @Param("planId") String planId,
            @Param("summary") String summary,
            @Param("status") String status,
            @Param("itemsJson") String itemsJson,
            @Param("createdAt") LocalDateTime createdAt);

    BatchRow find(@Param("batchId") String batchId);

    List<BatchRow> listByPlan(@Param("planId") String planId);

    List<BatchRow> listPendingByPlan(@Param("planId") String planId);

    int decide(
            @Param("batchId") String batchId,
            @Param("status") String status,
            @Param("itemsJson") String itemsJson,
            @Param("decidedBy") String decidedBy,
            @Param("note") String note,
            @Param("decidedAt") LocalDateTime decidedAt);
}
