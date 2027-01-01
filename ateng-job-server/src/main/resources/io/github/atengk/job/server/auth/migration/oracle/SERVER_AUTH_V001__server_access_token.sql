-- ateng-job-server 专属可选迁移（Oracle 19c/21c/23ai 方言，ADR-0014：仅独立服务端 ACCESS_TOKEN 模式启用）
-- 注：导出供 DBA 执行时会自动包装为 PL/SQL 幂等异常块（捕获 ORA-00955 / ORA-01408 / ORA-01430）。

CREATE TABLE ateng_job_access_token (
    id                         VARCHAR2(36)   NOT NULL,
    principal_id               VARCHAR2(128)  NOT NULL,
    display_name               VARCHAR2(255)  NOT NULL,
    token_prefix               VARCHAR2(32)   NOT NULL,
    token_hash                 VARCHAR2(64)   NOT NULL,
    permissions_json           CLOB           NOT NULL,
    allowed_worker_groups_json CLOB           NOT NULL,
    can_manage_tokens          NUMBER(5)      NOT NULL,
    description                VARCHAR2(1024),
    expires_at                 NUMBER(19),
    revoked_at                 NUMBER(19),
    revoked_by                 VARCHAR2(128),
    last_used_at               NUMBER(19),
    created_by                 VARCHAR2(128)  NOT NULL,
    created_at                 NUMBER(19)     NOT NULL,
    updated_by                 VARCHAR2(128)  NOT NULL,
    updated_at                 NUMBER(19)     NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_access_token_hash UNIQUE (token_hash)
);

CREATE INDEX idx_ateng_job_token_principal
    ON ateng_job_access_token (principal_id, created_at);

CREATE INDEX idx_ateng_job_token_status
    ON ateng_job_access_token (revoked_at, expires_at, created_at);
