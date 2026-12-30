-- ateng-job M3 增量平滑迁移脚本（MySQL 8.0+ 方言，通过 information_schema 动态判断确保重复执行 100% 幂等）
-- 覆盖：DynamicSharding 分片配额与容错列、受控 output_json 与幂等分片索引、WorkflowDefinition/WorkflowRevision/WorkflowRun/WorkflowNodeRun 四表

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_definition'
              AND LOWER(column_name) = 'shard_max_concurrency'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_definition ADD COLUMN shard_max_concurrency INT NOT NULL DEFAULT 0'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_definition'
              AND LOWER(column_name) = 'shard_fail_fast'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_definition ADD COLUMN shard_fail_fast SMALLINT NOT NULL DEFAULT 0'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_definition'
              AND LOWER(column_name) = 'shard_reduce_on_partial_failure'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_definition ADD COLUMN shard_reduce_on_partial_failure SMALLINT NOT NULL DEFAULT 0'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(column_name) = 'output_json'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution ADD COLUMN output_json LONGTEXT'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(column_name) = 'shard_index'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution ADD COLUMN shard_index INT'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(column_name) = 'shard_total'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution ADD COLUMN shard_total INT'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(column_name) = 'shard_dedup_key'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution ADD COLUMN shard_dedup_key VARCHAR(64)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(column_name) = 'resumed_from_execution_id'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution ADD COLUMN resumed_from_execution_id VARCHAR(36)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(column_name) = 'workflow_node_id'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution ADD COLUMN workflow_node_id VARCHAR(128)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(index_name) = 'idx_ateng_job_exec_parent_shard'
        ),
        'SELECT 1',
        'CREATE INDEX idx_ateng_job_exec_parent_shard ON ateng_job_execution (parent_execution_id, shard_index)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(index_name) = 'uk_ateng_job_exec_shard_dedup'
        ),
        'SELECT 1',
        'CREATE UNIQUE INDEX uk_ateng_job_exec_shard_dedup ON ateng_job_execution (shard_dedup_key)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution'
              AND LOWER(index_name) = 'idx_ateng_job_exec_root'
        ),
        'SELECT 1',
        'CREATE INDEX idx_ateng_job_exec_root ON ateng_job_execution (root_execution_id, created_at)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution_active'
              AND LOWER(column_name) = 'parent_execution_id'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution_active ADD COLUMN parent_execution_id VARCHAR(36)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution_active'
              AND LOWER(column_name) = 'execution_kind'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_execution_active ADD COLUMN execution_kind VARCHAR(32) NOT NULL DEFAULT ''STANDARD'''
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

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

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_execution_active'
              AND LOWER(index_name) = 'idx_ateng_job_active_parent'
        ),
        'SELECT 1',
        'CREATE INDEX idx_ateng_job_active_parent ON ateng_job_execution_active (parent_execution_id, status)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;

CREATE TABLE IF NOT EXISTS ateng_job_workflow (
    id                      VARCHAR(36)   NOT NULL,
    tenant_id               VARCHAR(64)   NOT NULL,
    workflow_key            VARCHAR(128)  NOT NULL,
    display_name            VARCHAR(255)  NOT NULL,
    description             VARCHAR(1024),
    dag_json                LONGTEXT      NOT NULL,
    trigger_type            VARCHAR(32)   NOT NULL,
    trigger_config          LONGTEXT      NOT NULL,
    default_input           LONGTEXT,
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
    CONSTRAINT uk_ateng_job_wf_tenant_key UNIQUE (tenant_id, workflow_key),
    INDEX idx_ateng_job_wf_scan (enabled, next_fire_at),
    INDEX idx_ateng_job_wf_calendar (tenant_id, calendar_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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
    snapshot_json          LONGTEXT     NOT NULL,
    diff_summary           LONGTEXT,
    created_at             BIGINT       NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_rev_no UNIQUE (workflow_id, revision_no),
    INDEX idx_ateng_job_wf_rev_key (tenant_id, workflow_key, revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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
    input_json          LONGTEXT,
    dag_snapshot_json   LONGTEXT      NOT NULL,
    resumed_from_run_id VARCHAR(36),
    result_summary      VARCHAR(2048),
    error_code          VARCHAR(64),
    error_message       VARCHAR(2048),
    version             BIGINT        NOT NULL,
    created_at          BIGINT        NOT NULL,
    updated_at          BIGINT        NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_run_active_biz UNIQUE (active_biz_key_hash),
    INDEX idx_ateng_job_wf_run_tenant_ct (tenant_id, created_at),
    INDEX idx_ateng_job_wf_run_wf_status (workflow_id, status, created_at),
    INDEX idx_ateng_job_wf_run_retention (status, finished_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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
    output_json              LONGTEXT,
    error_code               VARCHAR(64),
    error_message            VARCHAR(2048),
    started_at               BIGINT,
    finished_at              BIGINT,
    version                  BIGINT        NOT NULL,
    created_at               BIGINT        NOT NULL,
    updated_at               BIGINT        NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_wf_node_run UNIQUE (run_id, node_id),
    INDEX idx_ateng_job_wf_node_delay (status, resume_at),
    INDEX idx_ateng_job_wf_node_exec (execution_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
