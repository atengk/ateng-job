-- ateng-job v1.1 增量平滑迁移脚本（人大金仓 KingbaseES 方言，零破坏升级 V003 存量库）
-- 覆盖：WorkerNode 离线归因、运行环境观测元数据 JSON 与热/冷执行表按节点检索索引

ALTER TABLE ateng_job_worker_node
    ADD COLUMN IF NOT EXISTS offline_reason VARCHAR(32);

ALTER TABLE ateng_job_worker_node
    ADD COLUMN IF NOT EXISTS runtime_metadata TEXT;

CREATE INDEX IF NOT EXISTS idx_ateng_job_active_lease_owner
    ON ateng_job_execution_active (tenant_id, lease_owner);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_lease_owner
    ON ateng_job_execution (tenant_id, lease_owner, created_at);
