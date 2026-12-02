package io.agentscope.examples.payroll.skill;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/**
 * 技能发布复核请求（G4）：记录「哪一次的 {@code skill_version} 想成为 current」。
 *
 * <p>版本行在提交时已追加（正文进库可预览、可 diff），但 {@code skill_definition.current_version_id}
 * 不前移，直到审批通过。同一技能同一时刻最多一条 {@code PENDING}（库侧由 {@code (skill_id, pending_flag)}
 * 唯一键保证），多次保存会把这条待审请求改指向最新的暂存版本，审批人始终复核最新内容。
 *
 * @param targetVersionNo 暂存的目标版本序号（审批通过后成为 current）
 * @param currentVersionNo 提交时线上正在使用的版本序号（0 = 无版本行），供审批页做 diff 基线
 * @param revision 提交时的定义行 revision 令牌；审批时原样回传，不一致 409
 * @param reviewedAt 审批/驳回时间（epoch 毫秒，0 = 尚未复核）
 */
@JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy.class)
public record SkillPublishRequest(
        long requestId,
        String skillId,
        int targetVersionNo,
        int currentVersionNo,
        String contentHash,
        String targetDescription,
        boolean targetExecutionEnabled,
        String state,
        String changeNote,
        String submittedBy,
        long submittedAt,
        String reviewedBy,
        long reviewedAt,
        String reviewNote,
        String revision) {

    public static final String PENDING = "PENDING";
    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";
    public static final String WITHDRAWN = "WITHDRAWN";
}
