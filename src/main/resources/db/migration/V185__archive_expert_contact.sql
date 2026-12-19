ALTER TABLE expert_contact
    ADD COLUMN archived_at DATETIME(3) NULL,
    ADD COLUMN active_primary_email VARCHAR(255)
        GENERATED ALWAYS AS (CASE WHEN archived_at IS NULL THEN LOWER(TRIM(expert_email)) END) STORED,
    ADD INDEX idx_expert_contact_active_email (active_primary_email),
    ADD INDEX idx_expert_contact_archive_identity (orcid_id, archived_at),
    ADD INDEX idx_expert_contact_archived_at (archived_at, id);

ALTER TABLE expert_email_alias
    ADD COLUMN released_at DATETIME(3) NULL,
    ADD COLUMN active_normalized_email VARCHAR(255)
        GENERATED ALWAYS AS (CASE WHEN released_at IS NULL THEN normalized_email END) STORED,
    DROP INDEX uk_expert_email_alias_normalized_email,
    ADD UNIQUE INDEX uk_expert_alias_active_email (active_normalized_email);

CREATE TABLE expert_contact_archive (
    expert_contact_id BIGINT NOT NULL PRIMARY KEY,
    phase VARCHAR(24) NOT NULL,
    es_snapshots LONGTEXT NULL,
    failure_code VARCHAR(64) NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(3) NOT NULL,
    restore_actor VARCHAR(64) NULL,
    KEY idx_expert_archive_sync (phase, next_attempt_at),
    CONSTRAINT fk_expert_archive_contact FOREIGN KEY (expert_contact_id) REFERENCES expert_contact(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
