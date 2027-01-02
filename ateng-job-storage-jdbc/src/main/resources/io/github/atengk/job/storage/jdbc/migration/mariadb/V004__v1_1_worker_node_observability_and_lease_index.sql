-- ateng-job v1.1 增量平滑迁移脚本（MariaDB 10.6+ 方言，原生 IF NOT EXISTS 确保重复执行 100% 幂等）
-- 覆盖：WorkerNode 离线归因、运行环境观测元数据 JSON 与热/冷执行表按节点检索索引

ALTER TABLE ateng_job_worker_node
    ADD COLUMN IF NOT EXISTS offline_reason VARCHAR(32) NULL;

ALTER TABLE ateng_job_worker_node
    ADD COLUMN IF NOT EXISTS runtime_metadata LONGTEXT NULL;

ALTER TABLE ateng_job_execution_active
    ADD INDEX IF NOT EXISTS idx_ateng_job_active_lease_owner (tenant_id, lease_owner);

ALTER TABLE ateng_job_execution
    ADD INDEX IF NOT EXISTS idx_ateng_job_exec_lease_owner (tenant_id, lease_owner, created_at);
