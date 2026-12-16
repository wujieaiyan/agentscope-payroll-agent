package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.db.mapper.DevApprovalMapper;
import io.agentscope.examples.payroll.db.mapper.DevApprovalMapper.BatchRow;
import io.agentscope.examples.payroll.devteam.DevApprovalBatch;
import io.agentscope.examples.payroll.devteam.DevApprovalItem;
import io.agentscope.examples.payroll.devteam.DevApprovalStatus;
import io.agentscope.examples.payroll.domain.PayrollException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * G2 审批批次存储（P0-8）：一个批次一行，条目以 JSON 保存，条件更新保证只决策一次。
 *
 * <p>重复确认/打回返回当前状态，不重复执行；批次一旦离开 PENDING 不再被覆盖。
 */
public final class DevApprovalStore {

    public static final int MAX_SUMMARY = 500;
    public static final int MAX_NOTE = 500;
    private static final int MAX_PLAN_ID = 64;
    private static final Pattern PLAN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<DevApprovalItem>> ITEM_LIST = new TypeReference<>() {};

    private final DevApprovalMapper mapper;

    public DevApprovalStore(DevApprovalMapper mapper) {
        this.mapper = mapper;
    }

    public DevApprovalBatch create(String planId, String summary, List<DevApprovalItem> items) {
        String plan = requirePlan(planId);
        if (items == null || items.isEmpty()) {
            throw new PayrollException("审批批次至少需要一个补丁条目");
        }
        String batchId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        String summaryValue = trimTo(summary, MAX_SUMMARY);
        mapper.create(
                batchId,
                plan,
                summaryValue,
                DevApprovalStatus.PENDING.wireName(),
                toJson(items),
                now);
        return new DevApprovalBatch(
                batchId,
                plan,
                summaryValue,
                DevApprovalStatus.PENDING,
                List.copyOf(items),
                "",
                "",
                now,
                null);
    }

    public Optional<DevApprovalBatch> find(String batchId) {
        if (batchId == null || batchId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.find(batchId.trim())).map(DevApprovalStore::map);
    }

    public List<DevApprovalBatch> list(String planId) {
        String plan = requirePlan(planId);
        return mapAll(mapper.listByPlan(plan));
    }

    public List<DevApprovalBatch> listPending(String planId) {
        String plan = requirePlan(planId);
        return mapAll(mapper.listPendingByPlan(plan));
    }

    /** 条件更新：仅 PENDING 批次可决策；返回 false 表示已被其他请求决策。 */
    public boolean decide(
            String batchId,
            DevApprovalStatus status,
            List<DevApprovalItem> items,
            String decidedBy,
            String note) {
        if (batchId == null || batchId.isBlank()) {
            throw new PayrollException("批次 id 不能为空");
        }
        if (status == null || status == DevApprovalStatus.PENDING) {
            throw new PayrollException("决策状态必须为 approved/rejected/stale");
        }
        if (items == null || items.isEmpty()) {
            throw new PayrollException("审批条目不能为空");
        }
        return mapper.decide(
                        batchId.trim(),
                        status.wireName(),
                        toJson(items),
                        trimTo(decidedBy, 64),
                        trimTo(note, MAX_NOTE),
                        LocalDateTime.now())
                > 0;
    }

    private static List<DevApprovalBatch> mapAll(List<BatchRow> rows) {
        List<DevApprovalBatch> batches = new ArrayList<>(rows.size());
        for (BatchRow row : rows) {
            batches.add(map(row));
        }
        return List.copyOf(batches);
    }

    private static DevApprovalBatch map(BatchRow row) {
        return new DevApprovalBatch(
                row.batchId(),
                row.planId(),
                row.summary(),
                DevApprovalStatus.parse(row.status()).orElse(DevApprovalStatus.PENDING),
                fromJson(row.itemsJson()),
                row.decidedBy(),
                row.note(),
                row.createdAt(),
                row.decidedAt());
    }

    private static String toJson(List<DevApprovalItem> items) {
        try {
            return JSON.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化审批条目失败：" + e.getMessage(), e);
        }
    }

    private static List<DevApprovalItem> fromJson(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        try {
            List<DevApprovalItem> items = JSON.readValue(value, ITEM_LIST);
            return items == null ? List.of() : List.copyOf(items);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("解析审批条目失败：" + e.getMessage(), e);
        }
    }

    private static String requirePlan(String planId) {
        String plan = planId == null ? "" : planId.trim();
        if (plan.isEmpty() || plan.length() > MAX_PLAN_ID || !PLAN_ID.matcher(plan).matches()) {
            throw new PayrollException("计划 id 非法：" + planId);
        }
        return plan;
    }

    private static String trimTo(String value, int maxLength) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }
}
