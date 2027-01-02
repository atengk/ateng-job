-- ateng-job v1.1 增量平滑迁移脚本（MySQL 8.0+ 方言，通过 information_schema 动态判断确保重复执行 100% 幂等）
-- 覆盖：WorkerNode 离线归因、运行环境观测元数据 JSON 与热/冷执行表按节点检索索引

SET @ateng_ddl_stmt = (
    SELECT IF(
        EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE()
              AND LOWER(table_name) = 'ateng_job_worker_node'
              AND LOWER(column_name) = 'offline_reason'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_worker_node ADD COLUMN offline_reason VARCHAR(32) NULL'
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
              AND LOWER(table_name) = 'ateng_job_worker_node'
              AND LOWER(column_name) = 'runtime_metadata'
        ),
        'SELECT 1',
        'ALTER TABLE ateng_job_worker_node ADD COLUMN runtime_metadata LONGTEXT NULL'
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
              AND LOWER(table_name) = 'ateng_job_execution_active'
              AND LOWER(index_name) = 'idx_ateng_job_active_lease_owner'
        ),
        'SELECT 1',
        'CREATE INDEX idx_ateng_job_active_lease_owner ON ateng_job_execution_active (tenant_id, lease_owner)'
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
              AND LOWER(index_name) = 'idx_ateng_job_exec_lease_owner'
        ),
        'SELECT 1',
        'CREATE INDEX idx_ateng_job_exec_lease_owner ON ateng_job_execution (tenant_id, lease_owner, created_at)'
    )
);
PREPARE ateng_ddl_exec FROM @ateng_ddl_stmt;
EXECUTE ateng_ddl_exec;
DEALLOCATE PREPARE ateng_ddl_exec;
