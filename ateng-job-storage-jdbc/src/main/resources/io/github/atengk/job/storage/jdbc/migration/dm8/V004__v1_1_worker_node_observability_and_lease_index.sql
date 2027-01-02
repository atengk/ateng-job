-- ateng-job v1.1 增量平滑迁移脚本（达梦 DM8 方言，零破坏升级 V003 存量库）
-- 注：DM8 不支持 ADD COLUMN IF NOT EXISTS，重复执行由迁移器与验证剧本按重复列错误码 (-2116 / -2114 / 42S21) 幂等跳过。

ALTER TABLE ateng_job_worker_node
    ADD COLUMN offline_reason VARCHAR(32);

ALTER TABLE ateng_job_worker_node
    ADD COLUMN runtime_metadata CLOB;

CREATE INDEX IF NOT EXISTS idx_ateng_job_active_lease_owner
    ON ateng_job_execution_active (tenant_id, lease_owner);

CREATE INDEX IF NOT EXISTS idx_ateng_job_exec_lease_owner
    ON ateng_job_execution (tenant_id, lease_owner, created_at);
