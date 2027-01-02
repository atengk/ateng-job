# 多库方言、扩展与 DBA 运维

> **场景痛点**：企业生产数据库不仅涵盖主流开源关系库与国产信创数据库，还常遇到 OceanBase、TiDB、GaussDB、SQL Server 等内置列表之外的数据库；同时生产 DBA 通常要求独立 Schema 隔离、严禁应用账号拥有 DDL 建表权限，并在 PgBouncer 等连接池环境下保持高可靠运行。

## 1. 三层数据库兼容架构与内置 8 库矩阵

AtengJob 采用**三层可扩展数据库方言架构**（详见 [ADR-0009](https://github.com/atengk/ateng-job/blob/main/docs/adr/0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md)）：

1. **第一层（8 套内置一等方言）**：自动按 JDBC 产品名/URL 精准识别 PostgreSQL、MySQL 8+、MariaDB、达梦 DM8、人大金仓 KingbaseES、Oracle、H2 与 SQLite；
2. **第二层（显式复用协议兼容方言或 `ansi` 通用兜底）**：在 `ateng.job.storage.dialect: auto`（默认）遇到未知数据库时**直接快速失败**并打印可行动修复指引，绝不静默误判；运维可按下方映射表显式指定协议兼容方言（如 `mysql` / `postgresql` / `oracle`），或对 ANSI SQL 兼容库显式指定 `ateng.job.storage.dialect: ansi`；
3. **第三层（开发者自定义方言扩展口子）**：通过继承 `AbstractAnsiSqlDialect` 并注册 Spring `@Bean SqlDialect` 或 Java `ServiceLoader` `SqlDialectProvider` SPI，即可零修改内核源码扩展第 9+ 种数据库或覆写任意分页/DDL/异常识别细节。

| 阶梯 | 数据库（最低版本） | 并发抢占策略 | `bizKey` 冲突局部回滚 | 主键 / 时间 / 布尔映射 |
| :--- | :--- | :--- | :--- | :--- |
| **一等快路径** | PostgreSQL `14+` | 单语句 CTE `FOR UPDATE OF a SKIP LOCKED ... RETURNING` | `ON CONFLICT DO NOTHING` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **一等快路径** | MySQL `8.0+` | 短事务单表 `FOR UPDATE SKIP LOCKED` | `INSERT IGNORE` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **一等快路径** | MariaDB `10.6+` | 短事务单表 `FOR UPDATE SKIP LOCKED` | `INSERT IGNORE` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **ANSI 降级** | 达梦 DM8 | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **ANSI 降级** | 人大金仓 KingbaseES `V8/V9` | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **ANSI 降级** | Oracle `19c+` | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR2(36)` / `NUMBER(19)` / `NUMBER(5)` |
| **开发 / 单测** | H2 `2.x` | ANSI SQL + `version` 乐观锁 CAS | JDBC `Savepoint` | `VARCHAR(36)` / `BIGINT` / `SMALLINT` |
| **开发 / 单测** | SQLite `3.x` | ANSI SQL + `version` 乐观锁 CAS | `ON CONFLICT DO NOTHING` | `TEXT` / `INTEGER` / `INTEGER` |

> 所有内置与 `ansi` 方言的 `ateng_job_execution_active.active_biz_key_hash` 均为**单列可空 `UNIQUE`**，天然支持多行 `biz_key IS NULL` 并发共存且零冲突。

## 2. 8 库之外怎么办？协议兼容库方言映射表

对于广泛使用的国产分布式与云原生兼容协议数据库，无需编写代码，只需通过 `ateng.job.storage.dialect`（或环境变量 `ATENG_JOB_STORAGE_DIALECT`）显式指定其底层兼容方言，并在上线前用 `scripts/export-ddl.sh` 导出核对 SQL：

| 目标数据库 / 云服务 | 协议兼容模式 | 推荐配置 `ateng.job.storage.dialect` | 运维注意要点 |
| :--- | :--- | :--- | :--- |
| **OceanBase**（MySQL 租户） | MySQL 8 协议 | `mysql` | 确认租户支持 `FOR UPDATE SKIP LOCKED`；低版本若不支持请改用 `ansi` |
| **OceanBase**（Oracle 租户） | Oracle 协议 | `oracle` | 使用 `export-ddl.sh --dialect oracle` 导出并核验 PL/SQL 包装语句 |
| **TiDB**（v6.5+） | MySQL 8 协议 | `mysql`（或 `ansi`） | 若未开启悲观锁 `SKIP LOCKED` 或期望乐观锁路径，显式配置 `ansi` |
| **PolarDB MySQL / PolarDB-X** | MySQL 8 协议 | `mysql` | 兼容 InnoDB `SKIP LOCKED` 与 `INSERT IGNORE` |
| **TDSQL-C / GoldenDB** | MySQL 8 协议 | `mysql` | 确认 `ateng_job_*` 12 张表同库/同分片以保证同事务原子性 |
| **GaussDB / openGauss / MogDB** | PostgreSQL 协议 | `postgresql`（或 `ansi`） | 若驱动或版本与 PG `CTE SKIP LOCKED RETURNING` 有语法差异，切换为 `ansi` |
| **PolarDB PG / CockroachDB / YugabyteDB** | PostgreSQL 协议 | `postgresql` | 建议保持 `wakeup.postgres-listen-enabled: false`（自动走自适应轮询） |
| **其他 ANSI SQL:2008 关系库**（如 SQL Server 2012+ / DB2 / Derby 等） | 标准 ANSI SQL | `ansi`（快速验证）或自定义 `SqlDialectProvider` | 先用 `scripts/export-ddl.sh --dialect ansi` 导出标准 DDL 供 DBA 校验微调 |

配置示例：

```yaml
ateng:
  job:
    storage:
      # auto（默认，未知库快速失败）| postgresql | mysql | mariadb | dm8 | kingbase | oracle | h2 | sqlite | ansi | <自定义 SPI 名>
      dialect: ansi
    schema:
      auto-migrate: false
```

## 3. 开发者自定义数据库方言扩展指南

当目标数据库存在特殊分页语法（如旧版 `ROWNUM` / `TOP`）、专有时间函数（如 `SYSUTCDATETIME()`）、特有 `CLOB`/`NVARCHAR(MAX)` 类型或厂商专属唯一键错误码时，只需继承 `AbstractAnsiSqlDialect` 覆写差异方法即可完成适配。

### 步骤 A：继承 `AbstractAnsiSqlDialect` 实现方言

`AbstractAnsiSqlDialect` 已默认封装 ANSI `OPTIMISTIC_CAS` 抢占、JDBC `Savepoint` 冲突恢复、标准 `FETCH FIRST ? ROWS ONLY` / `OFFSET ? ROWS FETCH NEXT ? ROWS ONLY` 分页及常见 SQLState 匹配（经 `SqlStateMatcher` 识别 `23505`/`23000`、`42S01`/`42P07`、`40001`/`40P01`），仅需覆写差异点：

```java
package com.example.job.dialect;

import io.github.atengk.job.storage.jdbc.dialect.AbstractAnsiSqlDialect;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Optional;

public final class SqlServerDialect extends AbstractAnsiSqlDialect {

    @Override
    public String name() {
        return "sqlserver";
    }

    @Override
    public String currentTimestampSql() {
        return "SELECT SYSUTCDATETIME()";
    }

    @Override
    public boolean isUniqueConstraintViolation(SQLException ex) {
        // SQL Server 唯一索引/主键冲突错误码 2601 / 2627
        return hasErrorCode(ex, 2601, 2627) || super.isUniqueConstraintViolation(ex);
    }

    @Override
    public boolean isTableAlreadyExists(SQLException ex) {
        return hasErrorCode(ex, 2714) || super.isTableAlreadyExists(ex);
    }

    @Override
    public String applyLimit(String baseSql) {
        // SQL Server 2012+ 要求 ORDER BY + OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY
        return baseSql.stripTrailing() + " OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY";
    }

    @Override
    public String applyPage(String baseSql) {
        return baseSql.stripTrailing() + " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";
    }

    @Override
    public int bindPageParams(PreparedStatement ps, int startIndex, int limit, long offset) throws SQLException {
        ps.setLong(startIndex, offset);
        ps.setInt(startIndex + 1, limit);
        return startIndex + 2;
    }

    @Override
    public Optional<String> loadDdlScript(String version) {
        // 可选：直接提供自定义 DDL 文本，或留空回退类路径迁移脚本
        return Optional.empty();
    }
}
```

### 步骤 B：两种注册方式（按部署形态二选一）

#### 方式 1：嵌入式 Spring Boot 直接声明 `@Bean SqlDialect`（最高优先级）

`AtengJobAutoConfiguration` 对 `SqlDialect` 使用 `@ConditionalOnMissingBean`，宿主应用直接注入 Bean 即可立即接管：

```java
@Configuration
public class CustomDialectConfig {

    @Bean
    SqlDialect customSqlDialect() {
        return new SqlServerDialect();
    }
}
```

#### 方式 2：Java `ServiceLoader` SPI 打包（适配纯 Java 与独立 `ateng-job-server`）

1. 实现 `SqlDialectProvider`（默认 `priority() = DEFAULT_PRIORITY = -100` 排在内置 8 库之后，避免误抢；如需覆写某个内置库，可返回 `HIGH_PRIORITY = 100`）：

```java
package com.example.job.dialect;

import io.github.atengk.job.storage.jdbc.dialect.DialectDetectionContext;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialectProvider;

import java.util.Locale;
import java.util.Set;

public final class SqlServerDialectProvider implements SqlDialectProvider {

    @Override
    public String name() {
        return "sqlserver";
    }

    @Override
    public Set<String> aliases() {
        return Set.of("mssql", "microsoft-sql-server");
    }

    @Override
    public boolean supports(DialectDetectionContext context) {
        String product = context.databaseProductName().toLowerCase(Locale.ROOT);
        String url = context.jdbcUrl().toLowerCase(Locale.ROOT);
        return product.contains("microsoft sql server") || url.contains("jdbc:sqlserver:");
    }

    @Override
    public SqlDialect create() {
        return new SqlServerDialect();
    }
}
```

2. 在扩展 JAR 中创建服务注册文件 `META-INF/services/io.github.atengk.job.storage.jdbc.dialect.SqlDialectProvider`：

```text
com.example.job.dialect.SqlServerDialectProvider
```

3. 将该 JAR 放入宿主依赖，或放入 `ateng-job-server` 的外置 `./drivers`（容器内 `/app/drivers`）目录。无需重新打包服务端，自动探测与 `ATENG_JOB_STORAGE_DIALECT=sqlserver` 即可全链路生效。

## 4. DBA 独立 Schema 隔离与最小 DML 权限实践

生产数据库规范通常要求**表结构与业务表物理分 Schema** 且**运行时应用账号禁止拥有任何 DDL 权限**：

### 步骤 A：关闭应用期自动建表并导出目标方言 DDL

```yaml
ateng:
  job:
    schema:
      auto-migrate: false
```

纯 Java 环境等价配置：`-Dateng.job.schema.auto-migrate=false` 或 `SchemaMigrationConfig.disabled()`。

```bash
# 查看当前所有可用方言（含内置 8 套、ansi 与已挂载 SPI）
bash scripts/export-ddl.sh --list

# 导出全部可用方言全量 DDL（含 V001..V004，输出 ateng-job-<dialect>-V004.sql；修改源码后可追加 --rebuild）
bash scripts/export-ddl.sh --dialect all --out ./ddl

# 存量数据库平滑升级：按需导出 V002 / V003 / V004 增量脚本（输出 ateng-job-<dialect>-V004-incremental.sql）
bash scripts/export-ddl.sh --dialect all --version V004 --out ./ddl

# 按需导出单套方言（如 postgresql / dm8 / oracle / ansi）至标准输出交 DBA 审批
bash scripts/export-ddl.sh --dialect postgresql --stdout
bash scripts/export-ddl.sh --dialect postgresql --version V004 --stdout
bash scripts/export-ddl.sh --dialect ansi --out ./ddl

# 若独立部署 ateng-job-server 并启用 ACCESS_TOKEN / 复合模式，可附加导出专属 SERVER_AUTH_V001 建表脚本（纯嵌入式宿主无需导出）
bash scripts/export-ddl.sh --dialect all --include-server-auth --out ./ddl
bash scripts/export-ddl.sh --dialect postgresql --version SERVER_AUTH_V001 --stdout
```

预期产物包含 12 张核心 `ateng_job_*` 表（`schema_version`、`definition`、`execution`、`execution_active`、`execution_log`、`worker_node`、`calendar`、`definition_revision`、`workflow`、`workflow_revision`、`workflow_run`、`workflow_node_run`）、全部索引（含 `V004` 节点观测列与 `lease_owner` 索引）以及与内核 `JdbcSchemaMigrator` 完全一致的 `ateng_job_schema_version` 64 位 SHA-256 入账语句（`V001`、`V002`、`V003` 与 `V004`）；追加 `--include-server-auth` 或 `--version SERVER_AUTH_V001` 时额外包含独立服务端专属 `ateng_job_access_token` 单表 DDL。

### 步骤 B：创建独立 Schema 并授予应用账号最小 DML 权限（零 DDL）

#### PostgreSQL 生产最小权限范例

```sql
-- 1. 由 DBA 使用管理员账号创建独立 Schema 与只具 DML 权限的运行时角色
CREATE SCHEMA IF NOT EXISTS ateng_job;
CREATE ROLE ateng_job_app LOGIN PASSWORD 'YOUR_DB_PASSWORD';

-- 2. 在 ateng_job Schema 中执行导出的全量 ateng-job-postgresql-V004.sql（存量库按需执行 V002/V003/V004 增量脚本）
SET search_path TO ateng_job;
-- \i ./ddl/ateng-job-postgresql-V004.sql

-- 3. 仅授予 Schema USAGE 与 12 张核心表的最小 DML 权限（零 CREATE / ALTER / DROP 权限）
--    若为独立部署 ateng-job-server 并启用 ACCESS_TOKEN 模式，请同步执行 SERVER_AUTH_V001 建表脚本
--    并在下方 GRANT 列表中追加 ateng_job.ateng_job_access_token（纯嵌入式宿主无需此表）
GRANT USAGE ON SCHEMA ateng_job TO ateng_job_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON
  ateng_job.ateng_job_schema_version,
  ateng_job.ateng_job_definition,
  ateng_job.ateng_job_execution,
  ateng_job.ateng_job_execution_active,
  ateng_job.ateng_job_execution_log,
  ateng_job.ateng_job_worker_node,
  ateng_job.ateng_job_calendar,
  ateng_job.ateng_job_definition_revision,
  ateng_job.ateng_job_workflow,
  ateng_job.ateng_job_workflow_revision,
  ateng_job.ateng_job_workflow_run,
  ateng_job.ateng_job_workflow_node_run
TO ateng_job_app;
```

应用连接串显式指定 `currentSchema=ateng_job`（如需同时访问业务表以支持 `TransactionalEnqueue`，写为 `currentSchema=public,ateng_job` 或在业务与调度同库下配置 `search_path`）。

#### MySQL 8 / MariaDB 生产最小权限范例

```sql
CREATE DATABASE IF NOT EXISTS ateng_job DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'ateng_job_app'@'%' IDENTIFIED BY 'YOUR_DB_PASSWORD';
-- 先由 DBA 导入 ./ddl/ateng-job-mysql-V004.sql（存量库导入 V002/V003/V004 增量脚本），再仅授最小 DML 权限（零 DDL）
GRANT SELECT, INSERT, UPDATE, DELETE ON ateng_job.* TO 'ateng_job_app'@'%';
FLUSH PRIVILEGES;
```

> 若宿主应用存在多个 `DataSource`，可声明名为 `atengJobDataSource` 的专用 Bean 将调度表绑定至独立数据源；需要注意 `TransactionalEnqueue` 要求业务表与调度表位于同一数据库事务连接内。

## 5. 达梦 DM8 / 人大金仓 / Oracle 本地验证剧本

仓库提供无真实凭据、支持参数与环境变量覆写的六阶段验证剧本 `scripts/verify-xinchuang.sh`（覆盖 `V001 → V002 → V003 → V004` 多次幂等增量升级与热表回填、双空 `bizKey` 共存 + 重复非空拦截、双连接并发 CAS 抢占、`SAVEPOINT` 冲突不中止外层事务、`V002`/`V003`/`V004` 全部新表与观测列/索引校验，以及全量直建 `V004` 与增量升级的 12 表结构一致性核验）：

```bash
# 1. 预览全部目标执行步骤并导出三套 DDL（零数据库与 Docker 依赖）
bash scripts/verify-xinchuang.sh --target all --dry-run

# 2. 直连外部已启动实例实跑（以达梦 DM8 为例；通过 ATENG_JOB_DB_PASS 传入临时测试口令，避免口令留在命令行历史）
ATENG_JOB_DB_USER="YOUR_DM8_USER" \
ATENG_JOB_DB_PASS="YOUR_DM8_PASSWORD" \
bash scripts/verify-xinchuang.sh \
  --target dm8 \
  --driver-jar ./drivers/DmJdbcDriver18.jar \
  --jdbc-url jdbc:dm://127.0.0.1:5236

# 3. 也可不传 --jdbc-url，由脚本按环境变量镜像自动起停临时 Docker 容器（可选 --keep-container 保留容器排障）
ATENG_JOB_ORACLE_IMAGE="gvenzl/oracle-free:23-slim" \
ATENG_JOB_DB_USER="system" \
ATENG_JOB_DB_PASS="YOUR_TEST_PASSWORD" \
bash scripts/verify-xinchuang.sh --target oracle --driver-jar ./drivers/ojdbc11.jar
```

> 自动化多库混沌验证：运行 `./mvnw -B -V verify -pl ateng-job-engine -am -Ptestcontainers -Dateng.job.virtual-threads=true` 可通过 Testcontainers 对 PostgreSQL 16、MySQL 8.0 与 MariaDB 10.11 执行真实并发抢占、宕机 Failover 与同事务回滚回归。

## 6. PostgreSQL `LISTEN/NOTIFY` 与 PgBouncer 事务池护栏

启用 PostgreSQL 原生跨节点秒级唤醒：

```yaml
ateng:
  job:
    wakeup:
      postgres-listen-enabled: true
      postgres-channel: ateng_job_wakeup
```

**核心工程约束与韧性机制（`PostgresListenWakeupNotifier`）**：
- **通道名强制全小写正则 `^[a-z_][a-z0-9_]{0,62}$`**：避免 PostgreSQL 对未引号 `LISTEN` 折小写而 `pg_notify` 区分大小写造成的静默失效；
- **本 JVM 优先 + 异常严格吞噬**：`notifyDue(workerGroup)` 始终先零延迟唤醒本进程内监听者，再尽力发送 `pg_notify`；发送失败绝不向上抛异常污染外层业务事务；
- **5 态 `ListenerMode` 自动降级**：`IDLE` → `LISTENING` → 临时网络断连自动切入 `DEGRADED_RETRYING`（先触发补偿唤醒再指数退避重连，默认 `1s..30s`，恢复后补发补偿唤醒）→ 遇到 **PgBouncer Transaction Pooling（事务池）** 或非 PG 数据源时切入 `DEGRADED_FALLBACK_ONLY`，停止无效重连并无感退回自适应轮询（`200ms → 2s`），确保零丢任务；
- **纯 Java 细调参数**：`PostgresListenWakeupNotifier.builder(dataSource)` 开放 `channel`、`pollTimeout`（默认 `500ms`）、`pingInterval`（默认 `30s`）、`initialReconnectBackoff`（默认 `1s`）与 `maxReconnectBackoff`（默认 `30s`）。

## 7. 低冲击 Retention 历史自动清理

仅在 `scheduler.enabled=true` 的节点上按周期自动执行小批量、带批间停顿的历史清理：

```yaml
ateng:
  job:
    retention:
      enabled: true
      interval: 1h
      execution-retention: 30d
      log-retention: 7d
      offline-node-retention: 1h
      definition-revision-max-count: 100
      workflow-run-retention: 30d
      workflow-revision-max-count: 100
      batch-size: 500
      batch-pause: 100ms
```

**清理顺序与安全保护原理（`JdbcRetentionStore`）**：
1. 引擎启动后 **1 分钟** 即触发首次低冲击清扫（消除冷启动盲区），随后按 `interval` 周期依次清理六类历史数据：**过期终态 `JobExecution`（`execution-retention`） → 非活跃执行日志（`log-retention`） → 过期 `OFFLINE` 节点（`offline-node-retention`，默认 `1h`） → 超额 `DefinitionRevision` 审计修订（保留最新 `definition-revision-max-count` 条，默认 `100`） → 过期终态 `WorkflowRun` 及级联 `WorkflowNodeRun`（`workflow-run-retention`，默认 `30d`） → 超额 `WorkflowRevision` 审计修订（保留最新 `workflow-revision-max-count` 条，默认 `100`）**；
2. 采用**先查主键（`FETCH FIRST ? ROWS ONLY`）再同事务按主键小批删除**策略（并规避 Oracle 1000-IN 上限、MySQL/MariaDB 同表子查询 1093 限制与大范围长锁）；
3. 删除日志与执行行时**二次附加 `NOT EXISTS (SELECT 1 FROM ateng_job_execution_active ...)` 谓词**，裁剪修订行时二次附加 `revision_no < cutoff` 谓词，严格跳过活跃态任务与最新保留窗口内版本；每批最多删除 `500` 条并主动休眠 `100ms`，防止 WAL / Binlog 写放大与主从延迟尖峰。
