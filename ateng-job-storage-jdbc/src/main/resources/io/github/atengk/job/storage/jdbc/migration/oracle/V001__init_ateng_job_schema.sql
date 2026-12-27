-- ateng-job M1 核心表结构初始化脚本（Oracle 19c/21c/23ai 方言，ADR-0008 热冷双表、UUIDv7、UTC 毫秒 NUMBER(19)、NUMBER(5) 布尔）
-- 注：导出供 DBA 执行时会自动包装为 PL/SQL 幂等异常块（捕获 ORA-00955 / ORA-01408）。

CREATE TABLE ateng_job_schema_version (
    version      VARCHAR2(32)  NOT NULL,
    description  VARCHAR2(255) NOT NULL,
    checksum     VARCHAR2(64)  NOT NULL,
    installed_at NUMBER(19)    NOT NULL,
    execution_ms NUMBER(19)    NOT NULL,
    success      NUMBER(5)     NOT NULL,
    PRIMARY KEY (version)
);

CREATE TABLE ateng_job_definition (
    id                      VARCHAR2(36)   NOT NULL,
    tenant_id               VARCHAR2(64)   NOT NULL,
    definition_key          VARCHAR2(128)  NOT NULL,
    worker_group            VARCHAR2(64)   NOT NULL,
    handler_name            VARCHAR2(128)  NOT NULL,
    display_name            VARCHAR2(255)  NOT NULL,
    description             VARCHAR2(1024),
    trigger_type            VARCHAR2(32)   NOT NULL,
    trigger_config          CLOB           NOT NULL,
    default_params          CLOB,
    params_schema           CLOB,
    overlapping_policy      VARCHAR2(32)   NOT NULL,
    misfire_policy          VARCHAR2(32)   NOT NULL,
    misfire_threshold_ms    NUMBER(19)     NOT NULL,
    max_concurrency         NUMBER(10)     NOT NULL,
    max_queue_size          NUMBER(10)     NOT NULL,
    running_count           NUMBER(10)     NOT NULL,
    max_retries             NUMBER(10)     NOT NULL,
    retry_backoff_ms        NUMBER(19)     NOT NULL,
    failover_max_retries    NUMBER(10)     NOT NULL,
    timeout_ms              NUMBER(19)     NOT NULL,
    enabled                 NUMBER(5)      NOT NULL,
    next_fire_at            NUMBER(19),
    last_fire_at            NUMBER(19),
    consecutive_failures    NUMBER(10)     NOT NULL,
    alert_failure_threshold NUMBER(10)     NOT NULL,
    alert_cooldown_ms       NUMBER(19)     NOT NULL,
    last_alert_at           NUMBER(19),
    suppressed_alert_count  NUMBER(10)     NOT NULL,
    calendar_key            VARCHAR2(128),
    source                  VARCHAR2(32)   NOT NULL,
    updated_by              VARCHAR2(128),
    version                 NUMBER(19)     NOT NULL,
    created_at              NUMBER(19)     NOT NULL,
    updated_at              NUMBER(19)     NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_def_tenant_key UNIQUE (tenant_id, definition_key)
);

CREATE INDEX idx_ateng_job_def_scan
    ON ateng_job_definition (enabled, next_fire_at);

CREATE TABLE ateng_job_execution_active (
    id                  VARCHAR2(36)  NOT NULL,
    tenant_id           VARCHAR2(64)  NOT NULL,
    definition_id       VARCHAR2(36)  NOT NULL,
    definition_key      VARCHAR2(128) NOT NULL,
    worker_group        VARCHAR2(64)  NOT NULL,
    handler_name        VARCHAR2(128) NOT NULL,
    status              VARCHAR2(16)  NOT NULL,
    scheduled_at        NUMBER(19)    NOT NULL,
    attempt             NUMBER(10)    NOT NULL,
    lease_owner         VARCHAR2(128),
    lease_until         NUMBER(19),
    cancel_requested    NUMBER(5)     NOT NULL,
    biz_key             VARCHAR2(255),
    active_biz_key_hash VARCHAR2(64),
    target_node_id      VARCHAR2(128),
    version             NUMBER(19)    NOT NULL,
    created_at          NUMBER(19)    NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_exec_active_biz UNIQUE (active_biz_key_hash)
);

CREATE INDEX idx_ateng_job_active_claim
    ON ateng_job_execution_active (status, worker_group, scheduled_at, id);

CREATE INDEX idx_ateng_job_active_lease
    ON ateng_job_execution_active (status, lease_until);

CREATE INDEX idx_ateng_job_active_def
    ON ateng_job_execution_active (definition_id, status);

CREATE TABLE ateng_job_execution (
    id                  VARCHAR2(36)   NOT NULL,
    tenant_id           VARCHAR2(64)   NOT NULL,
    definition_id       VARCHAR2(36)   NOT NULL,
    definition_key      VARCHAR2(128)  NOT NULL,
    worker_group        VARCHAR2(64)   NOT NULL,
    handler_name        VARCHAR2(128)  NOT NULL,
    trigger_source      VARCHAR2(32)   NOT NULL,
    triggered_by        VARCHAR2(128),
    status              VARCHAR2(16)   NOT NULL,
    scheduled_at        NUMBER(19)     NOT NULL,
    started_at          NUMBER(19),
    finished_at         NUMBER(19),
    attempt             NUMBER(10)     NOT NULL,
    max_retries         NUMBER(10)     NOT NULL,
    failover_attempts   NUMBER(10)     NOT NULL,
    lease_owner         VARCHAR2(128),
    cancel_requested    NUMBER(5)      NOT NULL,
    biz_key             VARCHAR2(255),
    params_snapshot     CLOB,
    result_summary      VARCHAR2(2048),
    error_code          VARCHAR2(64),
    error_message       VARCHAR2(2048),
    error_stack         CLOB,
    trace_parent        VARCHAR2(128),
    target_node_id      VARCHAR2(128),
    parent_execution_id VARCHAR2(36),
    root_execution_id   VARCHAR2(36),
    created_at          NUMBER(19)     NOT NULL,
    updated_at          NUMBER(19)     NOT NULL,
    PRIMARY KEY (id)
);

CREATE INDEX idx_ateng_job_exec_tenant_ct
    ON ateng_job_execution (tenant_id, created_at);

CREATE INDEX idx_ateng_job_exec_def_ct
    ON ateng_job_execution (tenant_id, definition_key, created_at);

CREATE INDEX idx_ateng_job_exec_status_ct
    ON ateng_job_execution (tenant_id, status, created_at);

CREATE INDEX idx_ateng_job_exec_biz
    ON ateng_job_execution (tenant_id, biz_key);

CREATE INDEX idx_ateng_job_exec_retention
    ON ateng_job_execution (status, finished_at);

CREATE TABLE ateng_job_execution_log (
    execution_id VARCHAR2(36) NOT NULL,
    attempt      NUMBER(10)   NOT NULL,
    seq          NUMBER(19)   NOT NULL,
    tenant_id    VARCHAR2(64) NOT NULL,
    level        VARCHAR2(16) NOT NULL,
    logged_at    NUMBER(19)   NOT NULL,
    message      CLOB,
    PRIMARY KEY (execution_id, attempt, seq)
);

CREATE INDEX idx_ateng_job_log_retention
    ON ateng_job_execution_log (logged_at);

CREATE TABLE ateng_job_worker_node (
    node_id             VARCHAR2(128) NOT NULL,
    worker_group        VARCHAR2(64)  NOT NULL,
    host_name           VARCHAR2(255),
    ip_address          VARCHAR2(64),
    roles_mask          NUMBER(10)    NOT NULL,
    registered_handlers CLOB          NOT NULL,
    max_concurrency     NUMBER(10)    NOT NULL,
    active_count        NUMBER(10)    NOT NULL,
    status              VARCHAR2(16)  NOT NULL,
    started_at          NUMBER(19)    NOT NULL,
    last_heartbeat_at   NUMBER(19)    NOT NULL,
    PRIMARY KEY (node_id)
);

CREATE INDEX idx_ateng_job_node_group
    ON ateng_job_worker_node (worker_group, status, last_heartbeat_at);
