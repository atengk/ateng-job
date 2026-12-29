-- ateng-job M2 增量平滑迁移脚本（MariaDB 10.6+ 方言，原生 IF NOT EXISTS 确保重复执行 100% 幂等）
-- 覆盖：BROADCAST 执行模式/父子分类、WorkerNode 接入模式、ExclusionCalendar 日历表与 DefinitionRevision 审计表

ALTER TABLE ateng_job_definition
    ADD COLUMN IF NOT EXISTS execution_mode VARCHAR(32) NOT NULL DEFAULT 'CLUSTER';

ALTER TABLE ateng_job_execution
    ADD COLUMN IF NOT EXISTS execution_kind VARCHAR(32) NOT NULL DEFAULT 'STANDARD';

ALTER TABLE ateng_job_execution
    ADD INDEX IF NOT EXISTS idx_ateng_job_exec_parent (parent_execution_id, created_at);

ALTER TABLE ateng_job_worker_node
    ADD COLUMN IF NOT EXISTS transport_mode VARCHAR(32) NOT NULL DEFAULT 'DIRECT_JDBC';

CREATE TABLE IF NOT EXISTS ateng_job_calendar (
    id           VARCHAR(36)   NOT NULL,
    tenant_id    VARCHAR(64)   NOT NULL,
    calendar_key VARCHAR(128)  NOT NULL,
    display_name VARCHAR(255)  NOT NULL,
    description  VARCHAR(1024),
    zone_id      VARCHAR(64)   NOT NULL,
    rules_json   LONGTEXT      NOT NULL,
    updated_by   VARCHAR(128),
    version      BIGINT        NOT NULL,
    created_at   BIGINT        NOT NULL,
    updated_at   BIGINT        NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_cal_tenant_key UNIQUE (tenant_id, calendar_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ateng_job_definition_revision (
    id                     VARCHAR(36)  NOT NULL,
    tenant_id              VARCHAR(64)  NOT NULL,
    definition_id          VARCHAR(36)  NOT NULL,
    definition_key         VARCHAR(128) NOT NULL,
    revision_no            BIGINT       NOT NULL,
    action                 VARCHAR(32)  NOT NULL,
    rollback_from_revision BIGINT,
    reason                 VARCHAR(512),
    operator               VARCHAR(128),
    snapshot_json          LONGTEXT     NOT NULL,
    diff_summary           LONGTEXT,
    created_at             BIGINT       NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_def_rev_no UNIQUE (definition_id, revision_no),
    INDEX idx_ateng_job_def_rev_key (tenant_id, definition_key, revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
