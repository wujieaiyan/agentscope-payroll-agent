package io.agentscope.examples.payroll.db;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.db.mapper.DevDeliveryMapper;
import io.agentscope.examples.payroll.db.mapper.DevDeliveryMapper.DeliveryRow;
import io.agentscope.examples.payroll.devteam.DevDelivery;
import io.agentscope.examples.payroll.devteam.DevDeliveryPatch;
import io.agentscope.examples.payroll.devteam.DevDeliveryStatus;
import io.agentscope.examples.payroll.domain.PayrollException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * G3 交付申请存储（P2-1）：一行一次交付，补丁引用与 PR 描述以 JSON/文本保存；
 * 条件更新保证同一申请只被执行一次，重复确认返回当前状态。
 */
public final class DevDeliveryStore {

    public static final int MAX_TITLE = 200;
    public static final int MAX_NOTE = 500;
    public static final int MAX_BRANCH = 100;
    private static final int MAX_PLAN_ID = 64;
    private static final int MAX_BODY = 20_000;
    private static final Pattern PLAN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");
    private static final Pattern BRANCH =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,99}");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<DevDeliveryPatch>> PATCH_LIST = new TypeReference<>() {};

    private final DevDeliveryMapper mapper;

    public DevDeliveryStore(DevDeliveryMapper mapper) {
        this.mapper = mapper;
    }

    public DevDelivery create(
            String planId,
            String branch,
            String baseCommit,
            String prTitle,
            String prBody,
            List<DevDeliveryPatch> patches) {
        String plan = requirePlan(planId);
        String branchValue = requireBranch(branch);
        if (patches == null || patches.isEmpty()) {
            throw new PayrollException("交付申请至少需要一份补丁");
        }
        String deliveryId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        String base = trimTo(baseCommit, 64);
        String title = trimTo(prTitle, MAX_TITLE);
        String body = trimTo(prBody, MAX_BODY);
        mapper.create(
                deliveryId,
                plan,
                branchValue,
                base,
                title,
                body,
                DevDeliveryStatus.PENDING.wireName(),
                toJson(patches),
                now);
        return new DevDelivery(
                deliveryId,
                plan,
                branchValue,
                base,
                title,
                body,
                DevDeliveryStatus.PENDING,
                List.copyOf(patches),
                "",
                "",
                "",
                now,
                null);
    }

    public Optional<DevDelivery> find(String deliveryId) {
        if (deliveryId == null || deliveryId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.find(deliveryId.trim())).map(DevDeliveryStore::map);
    }

    public List<DevDelivery> list(String planId) {
        String plan = requirePlan(planId);
        List<DeliveryRow> rows = mapper.listByPlan(plan);
        List<DevDelivery> deliveries = new ArrayList<>(rows.size());
        for (DeliveryRow row : rows) {
            deliveries.add(map(row));
        }
        return List.copyOf(deliveries);
    }

    /** 条件更新：仅 PENDING 可决策；返回 false 表示已被其他请求决策。 */
    public boolean decide(
            String deliveryId,
            DevDeliveryStatus status,
            String commitId,
            String decidedBy,
            String note) {
        if (deliveryId == null || deliveryId.isBlank()) {
            throw new PayrollException("交付申请 id 不能为空");
        }
        if (status == null || status == DevDeliveryStatus.PENDING) {
            throw new PayrollException("决策状态必须为 approved/rejected/stale");
        }
        return mapper.decide(
                        deliveryId.trim(),
                        status.wireName(),
                        trimTo(commitId, 64),
                        trimTo(decidedBy, 64),
                        trimTo(note, MAX_NOTE),
                        LocalDateTime.now())
                > 0;
    }

    private static DevDelivery map(DeliveryRow row) {
        return new DevDelivery(
                row.deliveryId(),
                row.planId(),
                row.branch(),
                row.baseCommit(),
                row.prTitle(),
                row.prBody(),
                DevDeliveryStatus.parse(row.status()).orElse(DevDeliveryStatus.PENDING),
                fromJson(row.patchesJson()),
                row.commitId(),
                row.decidedBy(),
                row.note(),
                row.createdAt(),
                row.decidedAt());
    }

    private static String toJson(List<DevDeliveryPatch> patches) {
        try {
            return JSON.writeValueAsString(patches);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化交付补丁失败：" + e.getMessage(), e);
        }
    }

    private static List<DevDeliveryPatch> fromJson(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        try {
            List<DevDeliveryPatch> patches = JSON.readValue(value, PATCH_LIST);
            return patches == null ? List.of() : List.copyOf(patches);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("解析交付补丁失败：" + e.getMessage(), e);
        }
    }

    private static String requirePlan(String planId) {
        String plan = planId == null ? "" : planId.trim();
        if (plan.isEmpty() || plan.length() > MAX_PLAN_ID || !PLAN_ID.matcher(plan).matches()) {
            throw new PayrollException("计划 id 非法：" + planId);
        }
        return plan;
    }

    public static String requireBranch(String branch) {
        String value = branch == null ? "" : branch.trim();
        if (value.isEmpty()
                || value.length() > MAX_BRANCH
                || !BRANCH.matcher(value).matches()
                || value.contains("..")
                || value.contains("//")
                || value.endsWith("/")
                || value.endsWith(".")
                || value.endsWith(".lock")) {
            throw new PayrollException("交付分支名非法：" + branch);
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        if (normalized.equals("main") || normalized.equals("master") || normalized.equals("head")) {
            throw new PayrollException("交付分支不能是默认分支：" + value);
        }
        return value;
    }

    private static String trimTo(String value, int maxLength) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }
}
