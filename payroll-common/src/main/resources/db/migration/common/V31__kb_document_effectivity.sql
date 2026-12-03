ALTER TABLE kb_document ADD COLUMN effective_from DATE NULL;
ALTER TABLE kb_document ADD COLUMN effective_to DATE NULL;
ALTER TABLE kb_document ADD COLUMN version_label VARCHAR(64) NULL;
ALTER TABLE kb_document ADD COLUMN content_version BIGINT NOT NULL DEFAULT 1;
