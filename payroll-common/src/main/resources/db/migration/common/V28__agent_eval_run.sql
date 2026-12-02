-- 效果闸门（G5）：eval 结果落库供回溯，不参与在线保存路径。
CREATE TABLE IF NOT EXISTS agent_eval_run (
    run_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    agent_id VARCHAR(128) NOT NULL,
    agent_version_no INT NOT NULL DEFAULT 0,
    prompt_versions VARCHAR(512) NOT NULL DEFAULT '',
    suite VARCHAR(64) NOT NULL,
    case_count INT NOT NULL DEFAULT 0,
    pass_count INT NOT NULL DEFAULT 0,
    token_in BIGINT NOT NULL DEFAULT 0,
    token_out BIGINT NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
    report_json LONGTEXT,
    created_by VARCHAR(128),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_agent_eval_run (agent_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
