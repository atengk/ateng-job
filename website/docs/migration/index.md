# 15 分钟迁移指南（总览与灰度切换清单）

> **场景痛点**：存量生产系统通常运行着数十上百个 XXL-JOB、Quartz 或 Spring `@Scheduled` 任务，直接一刀切替换容易引发漏跑、双跑或无法回滚。本指南提供概念映射表、三类源框架复制即用对照及**生产不停机灰度双跑切换清单**。

## 三大源框架核心对比与概念映射

全部概念严格对齐 AtengJob 领域术语（详见 [核心概念与架构原理](../guide/concepts.md)）：

| 维度 | XXL-JOB `3.5.0` | Quartz `v2.5.2` | Spring `@Scheduled`（+ ShedLock） | AtengJob（M1 + M2 + M3） |
| :--- | :--- | :--- | :--- | :--- |
| **可执行逻辑单元** | `@XxlJob` 方法 | `Job` 实现类 | `@Scheduled` 方法 | **`JobHandler`**（`@AtengJob` + `ShardingJobHandler` + 内置 `HttpJob`） |
| **受管调度配置** | `xxl_job_info` | `JobDetail` + `Trigger` | 代码硬编码注解 | **`JobDefinition`** + **`WorkflowDefinition`**（DB-Wins + 审计回滚） |
| **单次执行实例** | `xxl_job_log` | 无内置历史（仅内存事件） | 无内置历史 | **`JobExecution`**（6 态不可变 + 广播/动态切片 + `WorkflowRun` 断点续跑） |
| **在线节点注册** | `xxl_job_registry` | `QRTZ_SCHEDULER_STATE` | 无 | **`WorkerNode`**（`DIRECT_JDBC` / 跨库 `HTTP_PULL`） |
| **逻辑隔离分组** | `xxl_job_group` | `jobGroup` | 无 | **`WorkerGroup`** + **`TenantScope`**（环境隔离走物理库/Schema） |
| **数据库表数量** | 8 张（仅官方 MySQL） | 11 张 `QRTZ_*` | 0（加锁表 1 张） | **12 张（`V001..V004`）**（8 套内置方言 + `ansi` / SPI 扩展） |
| **并发防重叠** | 阻塞策略 | `@DisallowConcurrentExecution` | 仅单 JVM / 锁表 | **`OverlappingPolicy`**（默认 `SKIP`，支持 4 态 + `ExclusionCalendar`） |
| **执行日志** | 执行器本地磁盘文件 | 仅应用日志 | 仅应用日志 | **`JobLogStore`**（DB + 50k 裁剪 / Loki / S3 / ES / ClickHouse 全文检索 + SSE） |
| **独立进程依赖** | 必需独立 Admin + 账号表 | 无 | 无 | **可选**（支持同库嵌入与零 DB 跨库分布式中心双模） |
| **开源协议** | GPL-3.0 | Apache-2.0 | Apache-2.0 | Apache-2.0 |

## 分框架与版本升级直达指南

- [从 `1.0.0` 平滑升级至 `1.1.0`（`V004`） →](./v1.0-to-v1.1.md)（纯增量 `V004` 节点观测列与 `lease_owner` 索引、默认 `node-id` 端口防撞与离线节点 1h 清理治理）
- [从 `0.3.x` 平滑升级至 `1.0.0` GA →](./v0.3-to-v1.0.md)（零 DDL 变更、`HttpJob` 环境变量前缀白名单收紧迁移、双 Starter `ateng.job.mode` 与无损回滚）
- [从 M2（`V002`）平滑升级至 M3（`V003`） →](./v002-to-v003.md)（零停机 `V003` 增量 DDL、8 表 → 12 表、信创六阶段校验与默认全关安全升维）
- [从 M1（`V001`）平滑升级至 M2（`V002`） →](./v001-to-v002.md)（零停机增量 DDL、9 套方言脚本导出、默认全关安全升维与回滚预案）
- [从 XXL-JOB 2.4 / 3.x 迁移 →](./from-xxl-job.md)（覆盖 `@XxlJob`、`XxlJobHelper`、日志、动态分片 `DynamicSharding` 与 `WorkflowDag` 编排对照）
- [从 Quartz 迁移 →](./from-quartz.md)（11 张 `QRTZ_*` 表退场、`JobDataMap` 改造为强类型 `record` DTO）
- [从 Spring `@Scheduled` 迁移 →](./from-scheduled.md)（告别多副本重复跑与外挂 ShedLock 表）

## 15 分钟标准迁移节奏

1. **第 1–3 分钟（引入 Starter 与建表）**：业务工程引入 `ateng-job-spring-boot-starter`，复用既有数据源（生产建议设 `auto-migrate: false` 并用 `scripts/export-ddl.sh` 审批建表）。
2. **第 4–10 分钟（批量翻译 `JobHandler`）**：按下方对应框架的代码对照，将任务方法改写为 `@AtengJob` 并补齐强类型参数 `record`（`victools` 自动生成控制台表单 Schema）。
3. **第 11–13 分钟（预登记为暂停态）**：将迁入任务在代码或控制台初始设为 `enabled = false`（避免与旧调度器双跑），核对 `cron` 与显式 `zoneId`（如 `Asia/Shanghai`）的未来 5 次触发预演。
4. **第 14–15 分钟（逐批切流与验证）**：在控制台核验试运行（手动触发）日志与耗时无误后，按下方清单逐个关闭旧任务、启用新任务。

## 生产不停机灰度双跑切换清单

- [ ] **保持旧任务在线、新任务预注册为 `enabled: false`**：通过控制台逐一执行一次手动触发，验证入参 JSON Schema 表单、业务落库结果与 SSE 实时日志均正常。
- [ ] **检查并发与漏跑策略**：默认 `overlappingPolicy = SKIP` 与 `retryBackoffMs = 5000ms` 已偏向生产安全，对允许排队或并发的任务按需显式调整；对停机期间错过的窗口按业务幂等性显式选择 `misfirePolicy = IGNORE` 或 `FIRE_ONCE`。
- [ ] **核对隔离边界映射**：若从 PowerJob / SnailJob 等带 `Namespace` 概念的系统迁入，参考 [核心概念与架构原理](../guide/concepts.md) 将环境映射至独立数据库/Schema、将业务分组映射至 `WorkerGroup`、将租户映射至 `TenantScope`。
- [ ] **逐批切换（严禁同一任务双边同时开启）**：先暂停旧调度器中的单个任务（并确认无在途运行），立即在 AtengJob 控制台开启对应 `JobDefinition`。
- [ ] **观察至少 2~3 个触发周期**：在运行大盘观察成功率、执行时长趋势与告警计数，确认 `WorkerNode` 心跳与数据库 CPU 负载平稳。
- [ ] **保留一键回滚通道 7 天**：切流后 7 天内保留旧表/旧配置快照；如需回滚，只需在 AtengJob 控制台暂停定义并恢复旧调度器对应开关。
- [ ] **清理旧依赖与表**：稳定运行并归档历史数据后，移除旧调度框架依赖及 `QRTZ_*` / `xxl_job_*` / `shedlock` 历史表。
