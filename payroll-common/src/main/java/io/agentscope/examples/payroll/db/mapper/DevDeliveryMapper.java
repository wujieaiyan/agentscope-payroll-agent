package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code dev_deliveries} 的单语句读写；补丁引用以 JSON 文本进出，由 store 负责序列化。
 *
 * <p>{@code decide} 带 {@code status = 'pending'} 条件，返回 0 表示该申请已被其他请求决策。
 */
public interface DevDeliveryMapper {

    record DeliveryRow(
            String deliveryId,
            String planId,
            String branch,
            String baseCommit,
            String prTitle,
            String prBody,
            String status,
            String patchesJson,
            String commitId,
            String decidedBy,
            String note,
            LocalDateTime createdAt,
            LocalDateTime decidedAt) {}

    int create(
            @Param("deliveryId") String deliveryId,
            @Param("planId") String planId,
            @Param("branch") String branch,
            @Param("baseCommit") String baseCommit,
            @Param("prTitle") String prTitle,
            @Param("prBody") String prBody,
            @Param("status") String status,
            @Param("patchesJson") String patchesJson,
            @Param("createdAt") LocalDateTime createdAt);

    DeliveryRow find(@Param("deliveryId") String deliveryId);

    List<DeliveryRow> listByPlan(@Param("planId") String planId);

    int decide(
            @Param("deliveryId") String deliveryId,
            @Param("status") String status,
            @Param("commitId") String commitId,
            @Param("decidedBy") String decidedBy,
            @Param("note") String note,
            @Param("decidedAt") LocalDateTime decidedAt);
}
