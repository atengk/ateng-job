# 8 库方言与信创 DBA 迁移手册

> **场景痛点**：企业生产数据库通常禁止应用账号拥有 `CREATE TABLE` 等 DDL 权限，且需要同时覆盖主流开源关系库（PostgreSQL / MySQL 8 / MariaDB）与国产信创数据库（达梦 DM8 / 人大金仓 KingbaseES / Oracle），并在弱网或连接池（如 PgBouncer）环境下保持高可靠运行。

## 双阶梯 8 库兼容矩阵

| 阶梯 | 数据库 | 推荐最低版本 | 并发抢占策略 | `bizKey` 冲突局部回滚 | 主键 / 时间 / 布尔映射 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **一等快路径** | PostgreSQL | 14+ | 单语句 CTE `FOR UPDATE OF a SKIP LOCKED ... RETURNING` | `ON CONFLICT DO NOTHING` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **一等快路径** | MySQL | 8.0+ | 短事务单表 `FOR UPDATE SKIP LOCKED` | `INSERT IGNORE` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **一等快路径** | MariaDB | 10.6+ | 短事务单表 `FOR UPDATE SKIP LOCKED` | `INSERT IGNORE` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **ANSI 降级** | 达梦 DM8 | DM8 | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **ANSI 降级** | 人大金仓 KingbaseES | V8/V9 | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **ANSI 降级** | Oracle | 19c+ | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR2(36)` / `NUMBER(19)` / `NUMBER(5)` |
| **开发 / 单测** | H2 | 2.x | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **开发 / 单测** | SQLite | 3.x | ANSI SQL + `version` 乐观锁 CAS | `ON CONFLICT DO NOTHING` | `TEXT` / `INTEGER` / `INTEGER` |

> 所有 8 套方言的 `ateng_job_execution_active.active_biz_key_hash` 均为**单列可空 `UNIQUE`**，实测均支持多行 `biz_key IS NULL` 并发共存且零冲突。

## 生产关闭自动建表并导出全方言 DDL

1. **在生产配置中关闭启动期自动 DDL**（应用将零连接、零 DDL 启动，仅校验运行表结构可用）：

```yaml
ateng:
  job:
    schema:
      auto-migrate: false
```

纯 Java 环境等价配置：`-Dateng.job.schema.auto-migrate=false` 或 `SchemaMigrationConfig.disabled()`。

2. **使用官方脚本导出全方言幂等建表 SQL 交由 DBA 审批执行**：

```bash
# 导出全部 8 套方言 DDL（输出为 ateng-job-<dialect>-V001.sql）
bash scripts/export-ddl.sh --dialect all --out ./ddl

# 仅导出达梦 DM8 或 Oracle 脚本至标准输出
bash scripts/export-ddl.sh --dialect dm8 --stdout
bash scripts/export-ddl.sh --dialect oracle --stdout
```

3. **预期导出产物形态**：每份 SQL 均包含 6 张 `ateng_job_*` 表（`schema_version`、`definition`、`execution`、`execution_active`、`execution_log`、`worker_node`）、必要索引、以及末尾与内核 `JdbcSchemaMigrator` 完全一致的 `ateng_job_schema_version` 64 位 SHA-256 入账语句。

## 达梦 DM8 / 人大金仓 / Oracle 本地验证剧本

仓库提供无真实凭据、支持环境变量覆写的四阶段验证剧本 `scripts/verify-xinchuang.sh`（覆盖建表幂等、并发抢占、双空 `bizKey` 共存及 `Savepoint` 冲突不中止外层事务）：

```bash
# 1. 预览全部目标执行步骤（零数据库依赖）
bash scripts/verify-xinchuang.sh --target all --dry-run

# 2. 按目标数据库传入外部 JDBC 连接与占位环境变量实跑（示例：达梦 DM8）
export DM8_JDBC_URL="jdbc:dm://127.0.0.1:5236"
export DM8_DB_USER="YOUR_DM8_USER"
export DM8_DB_PASSWORD="YOUR_DM8_PASSWORD"
bash scripts/verify-xinchuang.sh --target dm8
```

> 自动化多库混沌验证：运行 `./mvnw -B -V verify -pl ateng-job-engine -am -Ptestcontainers -Dateng.job.virtual-threads=true` 可通过 Testcontainers 对 PostgreSQL 16、MySQL 8.0 与 MariaDB 10.11 执行真实并发抢占、宕机 Failover 与同事务回滚回归。

## PostgreSQL `LISTEN/NOTIFY` 与 PgBouncer 事务池提示

启用 PostgreSQL 原生跨节点秒级唤醒：

```yaml
ateng:
  job:
    wakeup:
      postgres-listen-enabled: true
      postgres-channel: ateng_job_wakeup
```

**重要部署约束**：

- PostgreSQL 原生 `LISTEN/NOTIFY` 要求**直连数据库会话或连接池的 Session Pooling 模式**；
- 若部署在 **PgBouncer Transaction Pooling（事务池）** 或非 PostgreSQL 数据源下，`PostgresListenWakeupNotifier` 会自动捕获限制并**无感降级回自适应退避轮询（`200ms → 2s`）**，保证零丢任务；连接瞬断时自动退避重连并在恢复后补发补偿唤醒。

## 低冲击 Retention 历史自动清理

仅在 `scheduler.enabled=true` 的节点上自动执行分批清理，严格跳过活跃态 `PENDING`/`RUNNING` 记录、活跃执行日志与 `ONLINE` 节点：

```yaml
ateng:
  job:
    retention:
      enabled: true
      interval: 1h
      execution-retention: 30d
      log-retention: 7d
      offline-node-retention: 24h
      batch-size: 500
      batch-pause: 100ms
```

**预期效果**：每清理 500 条历史数据主动停顿 100ms，避免长事务锁表与 WAL/Binlog 尖峰；对于千万级归档表，建议结合数据库分区或后续 M2 的 `Loki 3.0+` / `S3` 冷归档日志插件进一步降低数据库存储压力。
