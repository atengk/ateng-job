-- ateng-job v1.1 通用 ANSI SQL 增量平滑迁移模板（供 ateng.job.storage.dialect=ansi 与 DBA 适配参考）
-- 覆盖：WorkerNode 离线归因、运行环境观测元数据 JSON 与热/冷执行表按节点检索索引

ALTER TABLE ateng_job_worker_node
    ADD COLUMN offline_reason VARCHAR(32);

ALTER TABLE ateng_job_worker_node
    ADD COLUMN runtime_metadata CLOB;

CREATE INDEX IF NOT EXISTS idx_ateng_job_active_lease_owner
    ON ateng_job_execution_active (tenant_id, lease_owner);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_lease_owner
    ON ateng_job_execution (tenant_id, lease_owner, created_at);
