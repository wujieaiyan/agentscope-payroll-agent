-- 技能发布复核（G4）：提交—复核—生效。
-- 版本行照旧追加（正文先进库，可预览、可 diff），但 skill_definition.current_version_id 不前移，
-- 直到审批通过。pending_flag 仅在 state=PENDING 时为 1，其余为 NULL；唯一键 (skill_id, pending_flag)
-- 借「唯一索引允许多个 NULL」实现「同一技能同时只有一条待审」，避开 MySQL 与 H2 语法不一致的部分索引。
-- target_description / target_execution_enabled 暂存本次提交想要写入的元信息（正文之外的列），
-- 审批通过时与正文一起原子生效；不落这两列的话，暂存期的描述/执行开关改动会在审批时丢失。
CREATE TABLE IF NOT EXISTS skill_publish_request (
    request_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    skill_id VARCHAR(64) NOT NULL,
    target_version_id BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    target_description VARCHAR(512) NOT NULL DEFAULT '',
    target_execution_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    pending_flag TINYINT,
    change_note VARCHAR(200) NOT NULL DEFAULT '',
    submitted_by VARCHAR(128) NOT NULL,
    submitted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_by VARCHAR(128),
    reviewed_at TIMESTAMP,
    review_note VARCHAR(200) NOT NULL DEFAULT '',
    revision BIGINT NOT NULL,
    UNIQUE KEY uk_skill_publish_pending (skill_id, pending_flag),
    KEY idx_skill_publish_state (state, submitted_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
