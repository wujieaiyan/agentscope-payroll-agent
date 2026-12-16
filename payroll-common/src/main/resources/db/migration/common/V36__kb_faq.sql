CREATE TABLE kb_faq (
    faq_id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    series_id      BIGINT        NOT NULL,
    question       VARCHAR(500)  NOT NULL,
    answer         VARCHAR(2000) NOT NULL,
    status         VARCHAR(16)   NOT NULL DEFAULT 'ACTIVE',
    effective_from DATE          NULL,
    effective_to   DATE          NULL,
    revision       BIGINT        NOT NULL DEFAULT 1,
    created_by     BIGINT        NOT NULL,
    updated_by     BIGINT        NOT NULL,
    created_at     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_kb_faq_series_status (series_id, status),
    KEY idx_kb_faq_series_updated (series_id, updated_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE kb_faq_term (
    term_id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    faq_id          BIGINT       NOT NULL,
    series_id       BIGINT       NOT NULL,
    term_type       VARCHAR(16)  NOT NULL,
    term_text       VARCHAR(500) NOT NULL,
    normalized_term VARCHAR(500) NOT NULL,
    term_hash       CHAR(64)     NOT NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_kb_faq_term (series_id, term_hash),
    KEY idx_kb_faq_term_faq (faq_id),
    KEY idx_kb_faq_term_series (series_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
