-- ateng-job M3 增量平滑迁移脚本（人大金仓 KingbaseES 方言，零破坏升级 V001/V002 存量库）
-- 覆盖：DynamicSharding 分片配额与容错列、受控 output_json 与幂等分片索引、WorkflowDefinition/WorkflowRevision/WorkflowRun/WorkflowNodeRun 四表

ALTER TABLE ateng_job_definition
    ADD COLUMN IF NOT EXISTS shard_max_concurrency INT DEFAULT 0 NOT NULL;

ALTER TABLE ateng_job_definition
    ADD COLUMN IF NOT EXISTS shard_fail_fast SMALLINT DEFAULT 0 NOT NULL;

ALTER TABLE ateng_job_definition
    ADD COLUMN IF NOT EXISTS shard_reduce_on_partial_failure SMALLINT DEFAULT 0 NOT NULL;

ALTER TABLE ateng_job_execution
    ADD COLUMN IF NOT EXISTS output_json TEXT;

ALTER TABLE ateng_job_execution
    ADD COLUMN IF NOT EXISTS shard_index INT;

ALTER TABLE ateng_job_execution
    ADD COLUMN IF NOT EXISTS shard_total INT;

ALTER TABLE ateng_job_execution
    ADD COLUMN IF NOT EXISTS shard_dedup_key VARCHAR(64);

ALTER TABLE ateng_job_execution
    ADD COLUMN IF NOT EXISTS resumed_from_execution_id VARCHAR(36);

ALTER TABLE ateng_job_execution
    ADD COLUMN IF NOT EXISTS workflow_node_id VARCHAR(128);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_parent_shard
    ON ateng_job_execution (parent_execution_id, shard_index);

CREATE UNIQUE INDEX IF NOT EXISTS uk_ateng_job_exec_shard_dedup
    ON ateng_job_execution (shard_dedup_key);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_root
    ON ateng_job_execution (root_execution_id, created_at);

ALTER TABLE ateng_job_execution_active
    ADD COLUMN IF NOT EXISTS parent_execution_id VARCHAR(36);

ALTER TABLE ateng_job_execution_active
    ADD COLUMN IF NOT EXISTS execution_kind VARCHAR(32) DEFAULT 'STANDARD' NOT NULL;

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

CREATE INDEX IF NOT EXISTS idx_ateng_job_active_parent
    ON ateng_job_execution_active (parent_execution_id, status);

CREATE TABLE IF NOT EXISTS ateng_job_workflow (
    id                      VARCHAR(36)   NOT NULL,
    tenant_id               VARCHAR(64)   NOT NULL,
    workflow_key            VARCHAR(128)  NOT NULL,
    display_name            VARCHAR(255)  NOT NULL,
    description             VARCHAR(1024),
    dag_json                TEXT          NOT NULL,
    trigger_type            VARCHAR(32)   NOT NULL,
    trigger_config          TEXT          NOT NULL,
    default_input           TEXT,
    overlapping_policy      VARCHAR(32)   NOT NULL,
    misfire_policy          VARCHAR(32)   NOT NULL,
    misfire_threshold_ms    BIGINT        NOT NULL,
    failure_policy          VARCHAR(32)   NOT NULL,
    max_concurrency         INT           NOT NULL,
    max_queue_size          INT           NOT NULL,
    running_count           INT           NOT NULL,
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
    CONSTRAINT uk_ateng_job_wf_tenant_key UNIQUE (tenant_id, workflow_key)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_scan
    ON ateng_job_workflow (enabled, next_fire_at);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_calendar
    ON ateng_job_workflow (tenant_id, calendar_key);

CREATE TABLE IF NOT EXISTS ateng_job_workflow_revision (
    id                     VARCHAR(36)  NOT NULL,
    tenant_id              VARCHAR(64)  NOT NULL,
    workflow_id            VARCHAR(36)  NOT NULL,
    workflow_key           VARCHAR(128) NOT NULL,
    revision_no            BIGINT       NOT NULL,
    action                 VARCHAR(32)  NOT NULL,
    rollback_from_revision BIGINT,
    reason                 VARCHAR(512),
    operator               VARCHAR(128),
    snapshot_json          TEXT         NOT NULL,
    diff_summary           TEXT,
    created_at             BIGINT       NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_rev_no UNIQUE (workflow_id, revision_no)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_rev_key
    ON ateng_job_workflow_revision (tenant_id, workflow_key, revision_no);

CREATE TABLE IF NOT EXISTS ateng_job_workflow_run (
    id                  VARCHAR(36)   NOT NULL,
    tenant_id           VARCHAR(64)   NOT NULL,
    workflow_id         VARCHAR(36)   NOT NULL,
    workflow_key        VARCHAR(128)  NOT NULL,
    trigger_source      VARCHAR(32)   NOT NULL,
    triggered_by        VARCHAR(128),
    status              VARCHAR(16)   NOT NULL,
    failure_policy      VARCHAR(32)   NOT NULL,
    scheduled_at        BIGINT        NOT NULL,
    started_at          BIGINT,
    finished_at         BIGINT,
    cancel_requested    SMALLINT      NOT NULL,
    biz_key             VARCHAR(255),
    active_biz_key_hash VARCHAR(64),
    input_json          TEXT,
    dag_snapshot_json   TEXT          NOT NULL,
    resumed_from_run_id VARCHAR(36),
    result_summary      VARCHAR(2048),
    error_code          VARCHAR(64),
    error_message       VARCHAR(2048),
    version             BIGINT        NOT NULL,
    created_at          BIGINT        NOT NULL,
    updated_at          BIGINT        NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_run_active_biz UNIQUE (active_biz_key_hash)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_run_tenant_ct
    ON ateng_job_workflow_run (tenant_id, created_at);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_run_wf_status
    ON ateng_job_workflow_run (workflow_id, status, created_at);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_run_retention
    ON ateng_job_workflow_run (status, finished_at);

CREATE TABLE IF NOT EXISTS ateng_job_workflow_node_run (
    id                       VARCHAR(36)   NOT NULL,
    run_id                   VARCHAR(36)   NOT NULL,
    tenant_id                VARCHAR(64)   NOT NULL,
    node_id                  VARCHAR(128)  NOT NULL,
    node_type                VARCHAR(32)   NOT NULL,
    status                   VARCHAR(32)   NOT NULL,
    definition_key           VARCHAR(128),
    execution_id             VARCHAR(36),
    reused_from_execution_id VARCHAR(36),
    resume_at                BIGINT,
    output_json              TEXT,
    error_code               VARCHAR(64),
    error_message            VARCHAR(2048),
    started_at               BIGINT,
    finished_at              BIGINT,
    version                  BIGINT        NOT NULL,
    created_at               BIGINT        NOT NULL,
    updated_at               BIGINT        NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_node_run UNIQUE (run_id, node_id)
);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_node_delay
    ON ateng_job_workflow_node_run (status, resume_at);

CREATE INDEX IF NOT EXISTS idx_ateng_job_wf_node_exec
    ON ateng_job_workflow_node_run (execution_id);
