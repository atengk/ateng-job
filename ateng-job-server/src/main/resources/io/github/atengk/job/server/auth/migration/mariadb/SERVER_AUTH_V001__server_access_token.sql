-- ateng-job-server 专属可选迁移（MariaDB 10.6+ 方言，ADR-0014：仅独立服务端 ACCESS_TOKEN 模式启用）

CREATE TABLE IF NOT EXISTS ateng_job_access_token (
    id                         VARCHAR(36)   NOT NULL,
    principal_id               VARCHAR(128)  NOT NULL,
    display_name               VARCHAR(255)  NOT NULL,
    token_prefix               VARCHAR(32)   NOT NULL,
    token_hash                 VARCHAR(64)   NOT NULL,
    permissions_json           LONGTEXT      NOT NULL,
    allowed_worker_groups_json LONGTEXT      NOT NULL,
    can_manage_tokens          SMALLINT      NOT NULL,
    description                VARCHAR(1024),
    expires_at                 BIGINT,
    revoked_at                 BIGINT,
    revoked_by                 VARCHAR(128),
    last_used_at               BIGINT,
    created_by                 VARCHAR(128)  NOT NULL,
    created_at                 BIGINT        NOT NULL,
    updated_by                 VARCHAR(128)  NOT NULL,
    updated_at                 BIGINT        NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_access_token_hash UNIQUE (token_hash),
    INDEX idx_ateng_job_token_principal (principal_id, created_at),
    INDEX idx_ateng_job_token_status (revoked_at, expires_at, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
