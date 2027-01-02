-- ateng-job v1.1 增量平滑迁移脚本（Oracle 19c/21c/23ai 方言，零破坏升级 V003 存量库）
-- 注：导出供 DBA 执行时会自动包装为 PL/SQL 幂等异常块（捕获 ORA-00955 / ORA-01408 / ORA-01430）。

ALTER TABLE ateng_job_worker_node
    ADD (offline_reason VARCHAR2(32));

ALTER TABLE ateng_job_worker_node
    ADD (runtime_metadata CLOB);

CREATE INDEX idx_ateng_job_active_lease_owner
    ON ateng_job_execution_active (tenant_id, lease_owner);

CREATE INDEX idx_ateng_job_exec_lease_owner
    ON ateng_job_execution (tenant_id, lease_owner, created_at);
