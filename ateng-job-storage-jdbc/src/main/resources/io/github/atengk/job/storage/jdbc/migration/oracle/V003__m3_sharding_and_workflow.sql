-- ateng-job M3 增量平滑迁移脚本（Oracle 19c/21c/23ai 方言，零破坏升级 V001/V002 存量库）
-- 注：导出供 DBA 执行时会自动包装为 PL/SQL 幂等异常块（捕获 ORA-00955 / ORA-01408 / ORA-01430）。

ALTER TABLE ateng_job_definition
    ADD (shard_max_concurrency NUMBER(10) DEFAULT 0 NOT NULL);

ALTER TABLE ateng_job_definition
    ADD (shard_fail_fast NUMBER(5) DEFAULT 0 NOT NULL);

ALTER TABLE ateng_job_definition
    ADD (shard_reduce_on_partial_failure NUMBER(5) DEFAULT 0 NOT NULL);

ALTER TABLE ateng_job_execution
    ADD (output_json CLOB);

ALTER TABLE ateng_job_execution
    ADD (shard_index NUMBER(10));

ALTER TABLE ateng_job_execution
    ADD (shard_total NUMBER(10));

ALTER TABLE ateng_job_execution
    ADD (shard_dedup_key VARCHAR2(64));

ALTER TABLE ateng_job_execution
    ADD (resumed_from_execution_id VARCHAR2(36));

ALTER TABLE ateng_job_execution
    ADD (workflow_node_id VARCHAR2(128));

CREATE INDEX idx_ateng_job_exec_parent_shard
    ON ateng_job_execution (parent_execution_id, shard_index);

CREATE UNIQUE INDEX uk_ateng_job_exec_shard_dedup
    ON ateng_job_execution (shard_dedup_key);

CREATE INDEX idx_ateng_job_exec_root
    ON ateng_job_execution (root_execution_id, created_at);

ALTER TABLE ateng_job_execution_active
    ADD (parent_execution_id VARCHAR2(36));

ALTER TABLE ateng_job_execution_active
    ADD (execution_kind VARCHAR2(32) DEFAULT 'STANDARD' NOT NULL);

UPDATE ateng_job_execution_active
SET parent_execution_id = (
        SELECT e.parent_execution_id
        FROM ateng_job_execution e
        WHERE e.id = ateng_job_execution_active.id
    ),
    execution_kind = COALESCE(
        (
            SELECT e.execution_kind
            FROM ateng_job_execution e
            WHERE e.id = ateng_job_execution_active.id
        ),
        'STANDARD'
    )
WHERE EXISTS (
    SELECT 1
    FROM ateng_job_execution e
    WHERE e.id = ateng_job_execution_active.id
);

CREATE INDEX idx_ateng_job_active_parent
    ON ateng_job_execution_active (parent_execution_id, status);

CREATE TABLE ateng_job_workflow (
    id                      VARCHAR2(36)   NOT NULL,
    tenant_id               VARCHAR2(64)   NOT NULL,
    workflow_key            VARCHAR2(128)  NOT NULL,
    display_name            VARCHAR2(255)  NOT NULL,
    description             VARCHAR2(1024),
    dag_json                CLOB           NOT NULL,
    trigger_type            VARCHAR2(32)   NOT NULL,
    trigger_config          CLOB           NOT NULL,
    default_input           CLOB,
    overlapping_policy      VARCHAR2(32)   NOT NULL,
    misfire_policy          VARCHAR2(32)   NOT NULL,
    misfire_threshold_ms    NUMBER(19)     NOT NULL,
    failure_policy          VARCHAR2(32)   NOT NULL,
    max_concurrency         NUMBER(10)     NOT NULL,
    max_queue_size          NUMBER(10)     NOT NULL,
    running_count           NUMBER(10)     NOT NULL,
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
    CONSTRAINT uk_ateng_job_wf_tenant_key UNIQUE (tenant_id, workflow_key)
);

CREATE INDEX idx_ateng_job_wf_scan
    ON ateng_job_workflow (enabled, next_fire_at);

CREATE INDEX idx_ateng_job_wf_calendar
    ON ateng_job_workflow (tenant_id, calendar_key);

CREATE TABLE ateng_job_workflow_revision (
    id                     VARCHAR2(36)  NOT NULL,
    tenant_id              VARCHAR2(64)  NOT NULL,
    workflow_id            VARCHAR2(36)  NOT NULL,
    workflow_key           VARCHAR2(128) NOT NULL,
    revision_no            NUMBER(19)    NOT NULL,
    action                 VARCHAR2(32)  NOT NULL,
    rollback_from_revision NUMBER(19),
    reason                 VARCHAR2(512),
    operator               VARCHAR2(128),
    snapshot_json          CLOB          NOT NULL,
    diff_summary           CLOB,
    created_at             NUMBER(19)    NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_rev_no UNIQUE (workflow_id, revision_no)
);

CREATE INDEX idx_ateng_job_wf_rev_key
    ON ateng_job_workflow_revision (tenant_id, workflow_key, revision_no);

CREATE TABLE ateng_job_workflow_run (
    id                  VARCHAR2(36)   NOT NULL,
    tenant_id           VARCHAR2(64)   NOT NULL,
    workflow_id         VARCHAR2(36)   NOT NULL,
    workflow_key        VARCHAR2(128)  NOT NULL,
    trigger_source      VARCHAR2(32)   NOT NULL,
    triggered_by        VARCHAR2(128),
    status              VARCHAR2(16)   NOT NULL,
    failure_policy      VARCHAR2(32)   NOT NULL,
    scheduled_at        NUMBER(19)     NOT NULL,
    started_at          NUMBER(19),
    finished_at         NUMBER(19),
    cancel_requested    NUMBER(5)      NOT NULL,
    biz_key             VARCHAR2(255),
    active_biz_key_hash VARCHAR2(64),
    input_json          CLOB,
    dag_snapshot_json   CLOB           NOT NULL,
    resumed_from_run_id VARCHAR2(36),
    result_summary      VARCHAR2(2048),
    error_code          VARCHAR2(64),
    error_message       VARCHAR2(2048),
    version             NUMBER(19)     NOT NULL,
    created_at          NUMBER(19)     NOT NULL,
    updated_at          NUMBER(19)     NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_run_active_biz UNIQUE (active_biz_key_hash)
);

CREATE INDEX idx_ateng_job_wf_run_tenant_ct
    ON ateng_job_workflow_run (tenant_id, created_at);

CREATE INDEX idx_ateng_job_wf_run_wf_status
    ON ateng_job_workflow_run (workflow_id, status, created_at);

CREATE INDEX idx_ateng_job_wf_run_retention
    ON ateng_job_workflow_run (status, finished_at);

CREATE TABLE ateng_job_workflow_node_run (
    id                       VARCHAR2(36)   NOT NULL,
    run_id                   VARCHAR2(36)   NOT NULL,
    tenant_id                VARCHAR2(64)   NOT NULL,
    node_id                  VARCHAR2(128)  NOT NULL,
    node_type                VARCHAR2(32)   NOT NULL,
    status                   VARCHAR2(32)   NOT NULL,
    definition_key           VARCHAR2(128),
    execution_id             VARCHAR2(36),
    reused_from_execution_id VARCHAR2(36),
    resume_at                NUMBER(19),
    output_json              CLOB,
    error_code               VARCHAR2(64),
    error_message            VARCHAR2(2048),
    started_at               NUMBER(19),
    finished_at              NUMBER(19),
    version                  NUMBER(19)     NOT NULL,
    created_at               NUMBER(19)     NOT NULL,
    updated_at               NUMBER(19)     NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_node_run UNIQUE (run_id, node_id)
);

CREATE INDEX idx_ateng_job_wf_node_delay
    ON ateng_job_workflow_node_run (status, resume_at);

CREATE INDEX idx_ateng_job_wf_node_exec
    ON ateng_job_workflow_node_run (execution_id);
