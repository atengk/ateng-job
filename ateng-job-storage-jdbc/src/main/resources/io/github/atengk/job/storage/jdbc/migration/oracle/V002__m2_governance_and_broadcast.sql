-- ateng-job M2 增量平滑迁移脚本（Oracle 19c/21c/23ai 方言，零破坏升级 V001 存量库）
-- 注：导出供 DBA 执行时会自动包装为 PL/SQL 幂等异常块（捕获 ORA-00955 / ORA-01408 / ORA-01430）。

ALTER TABLE ateng_job_definition
    ADD (execution_mode VARCHAR2(32) DEFAULT 'CLUSTER' NOT NULL);

ALTER TABLE ateng_job_execution
    ADD (execution_kind VARCHAR2(32) DEFAULT 'STANDARD' NOT NULL);

CREATE INDEX idx_ateng_job_exec_parent
    ON ateng_job_execution (parent_execution_id, created_at);

ALTER TABLE ateng_job_worker_node
    ADD (transport_mode VARCHAR2(32) DEFAULT 'DIRECT_JDBC' NOT NULL);

CREATE TABLE ateng_job_calendar (
    id           VARCHAR2(36)   NOT NULL,
    tenant_id    VARCHAR2(64)   NOT NULL,
    calendar_key VARCHAR2(128)  NOT NULL,
    display_name VARCHAR2(255)  NOT NULL,
    description  VARCHAR2(1024),
    zone_id      VARCHAR2(64)   NOT NULL,
    rules_json   CLOB           NOT NULL,
    updated_by   VARCHAR2(128),
    version      NUMBER(19)     NOT NULL,
    created_at   NUMBER(19)     NOT NULL,
    updated_at   NUMBER(19)     NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_cal_tenant_key UNIQUE (tenant_id, calendar_key)
);

CREATE TABLE ateng_job_definition_revision (
    id                     VARCHAR2(36)  NOT NULL,
    tenant_id              VARCHAR2(64)  NOT NULL,
    definition_id          VARCHAR2(36)  NOT NULL,
    definition_key         VARCHAR2(128) NOT NULL,
    revision_no            NUMBER(19)    NOT NULL,
    action                 VARCHAR2(32)  NOT NULL,
    rollback_from_revision NUMBER(19),
    reason                 VARCHAR2(512),
    operator               VARCHAR2(128),
    snapshot_json          CLOB          NOT NULL,
    diff_summary           CLOB,
    created_at             NUMBER(19)    NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ateng_job_def_rev_no UNIQUE (definition_id, revision_no)
);

CREATE INDEX idx_ateng_job_def_rev_key
    ON ateng_job_definition_revision (tenant_id, definition_key, revision_no);
