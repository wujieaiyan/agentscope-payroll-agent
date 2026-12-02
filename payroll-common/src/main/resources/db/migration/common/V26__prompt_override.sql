-- 提示词运行期覆盖（G2）：classpath 仍是基线与默认值。
-- 档位不落库：可调白名单以配置 payroll.prompt.override.tunable-keys 为唯一来源，避免库与配置两处漂移。
-- 灰度（rollout）也不落库：按实例配置在快照刷新时判定一次，实例内所有用户同版本（D8）。
-- 与 V22 skill_definition/skill_version 同构：正文按版本追加，回滚只前移指针。
CREATE TABLE IF NOT EXISTS prompt_definition (
    prompt_key VARCHAR(64) PRIMARY KEY,
    baseline_path VARCHAR(200) NOT NULL,
    baseline_hash CHAR(64) NOT NULL DEFAULT '',
    current_version_id BIGINT,
    revision BIGINT NOT NULL,
    created_by VARCHAR(128),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by VARCHAR(128),
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS prompt_version (
    version_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    prompt_key VARCHAR(64) NOT NULL,
    version_no INT NOT NULL,
    body_md LONGTEXT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    content_length INT NOT NULL DEFAULT 0,
    change_note VARCHAR(200) NOT NULL DEFAULT '',
    created_by VARCHAR(128),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_prompt_version_no (prompt_key, version_no),
    KEY idx_prompt_version_hash (content_hash)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
