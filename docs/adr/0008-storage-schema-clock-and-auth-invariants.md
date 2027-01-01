---
status: accepted
date: 2026-12-27
---

# ADR-0008：热冷物理分表、跨库活跃唯一键、时钟并发配额与零表权限委派不变量

在 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) ~ [ADR-0007](./0007-project-coordinates-server-distribution-and-dx-standards.md) 锁定产品定位、纯 Java/JDBC 零污染内核与 M1/M2/M3 边界后，进入 M1 实现级规格设计阶段时，我们在物理持久化结构、跨 8 库兼容语义、多活集群时钟与并发槽位协同、以及嵌入式细粒度权限对接上做出了五项难以逆转且高度影响全仓一致性的底层架构裁决：

1. **双表热冷物理分离 + 单列可空 `active_biz_key_hash` 跨库唯一约束**：
   - 物理拆分为 `ateng_job_execution_active`（仅存放 `PENDING`/`RUNNING` 活跃行，进入终态时同事务 `DELETE`）与 `ateng_job_execution`（全量 6 态不可变历史冷表），使 `SKIP LOCKED`/CAS 认领、租约心跳与防重叠扫描恒定为活跃集规模，免疫千万级历史数据对调度热路径的索引膨胀；
   - 在 `ateng_job_execution_active` 上设立单列可空 `active_biz_key_hash VARCHAR(64)` 并施加单列 `UNIQUE` 约束（非空 `bizKey` 对长度定界 `(tenant_id, definition_key, biz_key)` 取 SHA-256 十六进制；无 `bizKey` 时为 `NULL`）。由于单列唯一索引在全部 8 种关系库（包括 Oracle 与达梦 DM8）均允许多行 `NULL`，彻底规避了 Oracle/DM8 复合唯一索引把 `(tenant_id, definition_key, NULL)` 判重的生产陷阱，且不依赖 PostgreSQL 独占的部分唯一索引；
   - `TransactionalEnqueue` 严格遵循“先插热表、热表影响 1 行再插冷表”顺序，并按方言隔离冲突恢复（PostgreSQL/SQLite 走 `ON CONFLICT DO NOTHING`、MySQL 8/MariaDB 走 `INSERT IGNORE`、Oracle/DM8/KingbaseES/H2 走 JDBC `Savepoint`），确保 `IGNORE_EXISTING` 冲突绝不中止宿主外层业务事务，且在活跃事务中通过提交后钩子触发 `ScheduleWakeupNotifier`。
2. **跨 8 库统一物理数据类型契约**：
   - `JobDefinition` 与 `JobExecution` 主键采用时间有序 **UUIDv7（`VARCHAR(36)`）**，消除各库自增主键/序列方言差异与零配置多副本 Snowflake 机器号协调成本，同时保持 B-Tree 顺序写入局部性；
   - 所有时间列统一存储 **UTC 毫秒时间戳（`BIGINT`）**，所有布尔列统一 **`SMALLINT`（`0`/`1`）**，根除跨数据库 JDBC 会话时区漂移、夏令时歧义、毫秒截断与 Oracle/DM8 布尔类型差异。
3. **数据库校准时钟（`DatabaseSyncedClock`）与定义级 `running_count` 原子配额**：
   - 内核全链路通过 `Clock` SPI 读取时间；生产默认装配 `DatabaseSyncedClock` 周期性校准数据库服务端时间偏移，消除 Active-Active 多节点 NTP 漂移，测试期直接注入可控 `Clock` 实现毫秒级确定性推进；
   - 在 `ateng_job_definition` 上维护原子列 `running_count`，在认领受并发上限约束的定义（含 `QUEUE` 与 `CANCEL_PREVIOUS` 零重叠等待）时同事务执行 `running_count = running_count + 1 WHERE running_count < max_concurrency`，终态或租约回收时递减并由租约巡检周期按热表实况自愈校准，避免 `SKIP LOCKED` 内嵌慢速关联子查询与跨节点并发超发。
4. **业务异常重试与宕机自愈额度解耦 + 集群持久化三阶防风暴告警**：
   - `maxRetries` 默认 `0`（保护非幂等业务不被意外重跑），`failoverMaxRetries` 独立默认 `1`（保障容器驱逐时至少自动迁移补跑一次，严格至多一次可显式置 `0`）；
   - 将连续失败计数（`consecutive_failures`）、上次告警时刻（`last_alert_at`）与抑制计数（`suppressed_alert_count`）持久化在 `ateng_job_definition` 上，确保 Active-Active 多副本集群下三阶防风暴与恢复通知的全局精确去重。
5. **零表细粒度权限委派（6 项语义原子 + 可选 `WorkerGroup` 数据域 + 独立服务端三态轻鉴权）**：
   - 坚守 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) 零自建用户/RBAC 表红线，在控制面固化 6 项固定语义权限原子（`ateng-job:read`、`ateng-job:log:read`、`ateng-job:definition:write`、`ateng-job:execution:trigger`、`ateng-job:execution:cancel`、`ateng-job:tenant:admin`），经 `AtengJobAuthProvider` SPI（适配 Sa-Token / Shiro / 自研 RBAC）及可选零代码 Spring Security `GrantedAuthority` 软桥接委派宿主裁决，未接细粒度权限时默认全放行零上手门槛；
   - `JobPrincipal` 携带可选 `allowedWorkerGroups` 并在后端查询/写操作与 SSE 流统一过滤，实现零额外表结构的多部门/业务线数据域隔离；后端通过 `/bootstrap` 下发主体权限驱动前端按钮显隐，同时所有 REST/SSE 接口强制服务端 403 拦截与操作人审计归因；独立运行 `ateng-job-server` 提供无表配置级三态鉴权（`NONE`、`STATIC_TOKEN`、`TRUSTED_HEADER`；后续由 [ADR-0014](./0014-server-managed-access-tokens-and-zero-user-boundary.md) 局部扩展为五态轻鉴权，允许独立服务端按需启用专属单表无用户 `ACCESS_TOKEN` 与复合 `TRUSTED_HEADER_OR_ACCESS_TOKEN` 模式，嵌入式零鉴权表与全平台零用户/RBAC 红线不变）。

## Considered Options

- **单张 `ateng_job_execution` 表 + 终态清空 `active_biz_key_hash`**：已被否决。虽减少一次热表写入，但千万级历史记录与热队列同表混合会持续劣化 `SKIP LOCKED` 扫描局部性与 PostgreSQL VACUUM 吞吐，背离热冷物理隔离目标。
- **使用复合唯一索引 `UNIQUE(tenant_id, definition_key, biz_key)` 或方言条件部分唯一索引**：已被否决。Oracle 与达梦 DM8 对包含非空前缀列的复合唯一索引将多行 `(tenant, def, NULL)` 判定为唯一键冲突；而 MySQL 8 与国产信创库缺乏标准 `WHERE` 部分唯一索引语法，强行分叉方言会放大一致性风险。
- **使用数据库自增 `BIGINT` / Snowflake 与原生 `TIMESTAMP` 列**：已被否决。自增序列在 Oracle/DM8/PostgreSQL/MySQL/SQLite 间语法割裂，Snowflake 在零配置嵌入式集群中引入机器号分配难题；原生 `TIMESTAMP` 长期受困于跨库驱动会话时区与精度差异。
- **在业务 `TransactionalEnqueue` 中捕获唯一键异常后继续执行**：已被否决。PostgreSQL 在事务内遇到未保护的约束异常会直接将整个外层事务标记为 aborted，导致宿主业务提交静默失败。
- **为支持企业按钮级权限与独立 `ateng-job-server` 而自建用户/角色/权限表**：已被否决。自建 RBAC 表会重蹈重型独立调度中心与宿主权限双套维护的覆辙；采用固定语义权限原子委派宿主 + 独立服务端配置级三态轻鉴权，既保持零账号表洁净度，又完整满足企业按钮级与部门数据域控权需求。

## Consequences

- **所有 M1 方言 DDL 必须遵守统一契约**：6 张表统一以 `ateng_job_` 为前缀，全量落地 UUIDv7、UTC 毫秒 `BIGINT`、`SMALLINT` 布尔与单列 `active_biz_key_hash` 唯一约束；Testcontainers 与信创验证剧本须显式覆盖多行 `biz_key IS NULL` 共存及 `TransactionalEnqueue` 冲突不中止宿主外层事务用例。
- **`running_count` 自愈测试义务**：租约过期回收与并发压测必须验证极端崩溃场景下 `running_count` 不出现永久泄露或负值。
- **前后端鉴权联动一致性**：任何新增控制面写操作端点都必须声明所属 `JobPermission` 并在集成测试中验证 403 拒绝与 `bootstrap` 权限字段同步；`sample-host-integration` 须提供 Spring Security 与 Sa-Token 两套权限映射示例。
