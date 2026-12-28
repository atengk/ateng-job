-- ateng-job M1 通用 ANSI SQL 表结构初始化模板（供 ateng.job.storage.dialect=ansi 与 DBA 适配参考）
-- 严格遵守 ADR-0008：热冷物理双表、UUIDv7 VARCHAR(36)、UTC 毫秒 BIGINT、SMALLINT 布尔与单列可空 active_biz_key_hash UNIQUE

CREATE TABLE IF NOT EXISTS ateng_job_schema_version (
    version      VARCHAR(32)  NOT NULL,
    description  VARCHAR(255) NOT NULL,
    checksum     VARCHAR(64)  NOT NULL,
    installed_at BIGINT       NOT NULL,
    execution_ms BIGINT       NOT NULL,
    success      SMALLINT     NOT NULL,
    PRIMARY KEY (version)
);

CREATE TABLE IF NOT EXISTS ateng_job_definition (
    id                      VARCHAR(36)   NOT NULL,
    tenant_id               VARCHAR(64)   NOT NULL,
    definition_key          VARCHAR(128)  NOT NULL,
    worker_group            VARCHAR(64)   NOT NULL,
    handler_name            VARCHAR(128)  NOT NULL,
    display_name            VARCHAR(255)  NOT NULL,
    description             VARCHAR(1024),
    trigger_type            VARCHAR(32)   NOT NULL,
    trigger_config          CLOB          NOT NULL,
    default_params          CLOB,
    params_schema           CLOB,
    overlapping_policy      VARCHAR(32)   NOT NULL,
    misfire_policy          VARCHAR(32)   NOT NULL,
    misfire_threshold_ms    BIGINT        NOT NULL,
    max_concurrency         INT           NOT NULL,
    max_queue_size          INT           NOT NULL,
    running_count           INT           NOT NULL,
    max_retries             INT           NOT NULL,
    retry_backoff_ms        BIGINT        NOT NULL,
    failover_max_retries    INT           NOT NULL,
    timeout_ms              BIGINT        NOT NULL,
    enabled                 SMALLINT      NOT NULL,
    next_fire_at            BIGINT,
    last_fire_at            BIGINT,
    consecutive_failures    INT           NOT NULL,
    alert_failure_threshold INT           NOT NULL,
    alert_cooldown_ms       BIGINT        NOT NULL,
    last_alert_at           BIGINT,
    suppressed_alert_count  INT           NOT NULL,
    calendar_key            VARCHAR(128),
    source                  VARCHAR(32)   NOT NULL,
    updated_by              VARCHAR(128),
    version                 BIGINT        NOT NULL,
    created_at              BIGINT        NOT NULL,
    updated_at              BIGINT        NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_def_tenant_key UNIQUE (tenant_id, definition_key)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_def_scan
    ON ateng_job_definition (enabled, next_fire_at);

CREATE TABLE IF NOT EXISTS ateng_job_execution_active (
    id                  VARCHAR(36)  NOT NULL,
    tenant_id           VARCHAR(64)  NOT NULL,
    definition_id       VARCHAR(36)  NOT NULL,
    definition_key      VARCHAR(128) NOT NULL,
    worker_group        VARCHAR(64)  NOT NULL,
    handler_name        VARCHAR(128) NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    scheduled_at        BIGINT       NOT NULL,
    attempt             INT          NOT NULL,
    lease_owner         VARCHAR(128),
    lease_until         BIGINT,
    cancel_requested    SMALLINT     NOT NULL,
    biz_key             VARCHAR(255),
    active_biz_key_hash VARCHAR(64),
    target_node_id      VARCHAR(128),
    version             BIGINT       NOT NULL,
    created_at          BIGINT       NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_exec_active_biz UNIQUE (active_biz_key_hash)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_active_claim
    ON ateng_job_execution_active (status, worker_group, scheduled_at, id);

CREATE INDEX IF NOT EXISTS idx_ateng_job_active_lease
    ON ateng_job_execution_active (status, lease_until);

CREATE INDEX IF NOT EXISTS idx_ateng_job_active_def
    ON ateng_job_execution_active (definition_id, status);

CREATE TABLE IF NOT EXISTS ateng_job_execution (
    id                  VARCHAR(36)   NOT NULL,
    tenant_id           VARCHAR(64)   NOT NULL,
    definition_id       VARCHAR(36)   NOT NULL,
    definition_key      VARCHAR(128)  NOT NULL,
    worker_group        VARCHAR(64)   NOT NULL,
    handler_name        VARCHAR(128)  NOT NULL,
    trigger_source      VARCHAR(32)   NOT NULL,
    triggered_by        VARCHAR(128),
    status              VARCHAR(16)   NOT NULL,
    scheduled_at        BIGINT        NOT NULL,
    started_at          BIGINT,
    finished_at         BIGINT,
    attempt             INT           NOT NULL,
    max_retries         INT           NOT NULL,
    failover_attempts   INT           NOT NULL,
    lease_owner         VARCHAR(128),
    cancel_requested    SMALLINT      NOT NULL,
    biz_key             VARCHAR(255),
    params_snapshot     CLOB,
    result_summary      VARCHAR(2048),
    error_code          VARCHAR(64),
    error_message       VARCHAR(2048),
    error_stack         CLOB,
    trace_parent        VARCHAR(128),
    target_node_id      VARCHAR(128),
    parent_execution_id VARCHAR(36),
    root_execution_id   VARCHAR(36),
    created_at          BIGINT        NOT NULL,
    updated_at          BIGINT        NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_tenant_ct
    ON ateng_job_execution (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_def_ct
    ON ateng_job_execution (tenant_id, definition_key, created_at);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_status_ct
    ON ateng_job_execution (tenant_id, status, created_at);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_biz
    ON ateng_job_execution (tenant_id, biz_key);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_retention
    ON ateng_job_execution (status, finished_at);

CREATE TABLE IF NOT EXISTS ateng_job_execution_log (
    execution_id VARCHAR(36) NOT NULL,
    attempt      INT         NOT NULL,
    seq          BIGINT      NOT NULL,
    tenant_id    VARCHAR(64) NOT NULL,
    level        VARCHAR(16) NOT NULL,
    logged_at    BIGINT      NOT NULL,
    message      CLOB        NOT NULL,
    PRIMARY KEY (execution_id, attempt, seq)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_log_retention
    ON ateng_job_execution_log (logged_at);

CREATE TABLE IF NOT EXISTS ateng_job_worker_node (
    node_id             VARCHAR(128) NOT NULL,
    worker_group        VARCHAR(64)  NOT NULL,
    host_name           VARCHAR(255),
    ip_address          VARCHAR(64),
    roles_mask          INT          NOT NULL,
    registered_handlers CLOB         NOT NULL,
    max_concurrency     INT          NOT NULL,
    active_count        INT          NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    started_at          BIGINT       NOT NULL,
    last_heartbeat_at   BIGINT       NOT NULL,
    PRIMARY KEY (node_id)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_node_group
    ON ateng_job_worker_node (worker_group, status, last_heartbeat_at);
