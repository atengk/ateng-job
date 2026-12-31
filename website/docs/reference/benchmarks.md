# 公开可复现性能基准报告

> **场景痛点**：团队在决定“先用纯关系数据库嵌入式起步，还是按需引入 Redis 无状态唤醒、跨库 `HttpPullTransport` 与 Loki / S3 外置日志插件”时，最怕凭经验拍脑袋选型。本页完整公布由仓库内置 [`benchmarks/`](https://github.com/atengk/ateng-job/tree/main/benchmarks) 套件在真实 Docker 容器环境中自动化采集的 4 组核心实测指标与选型结论，任何开发者均可使用文末一键命令复现。

---

## 硬件与容器环境声明

| 维度 | 实测环境取值 |
| :--- | :--- |
| **采集时间 (UTC)** | `2026-12-30T01:19:28Z` |
| **操作系统与架构** | `Windows 11 10.0 (amd64)`（容器运行于 WSL 2 Linux Docker Engine） |
| **JVM 可用逻辑核数** | `12 vCPU` |
| **JDK 运行版本** | `Java 21.0.11` |
| **虚拟线程开关** | `true` |
| **压测档位** | `standard`（全套默认样本量） |
| **容器基础设施栈** | PostgreSQL 16-alpine / MySQL 8.0.40 / Redis 7-alpine / Grafana Loki 3.7.11 / MinIO (Docker Compose) |

> **口径说明**：本次基准全部开启数据库强持久化（PostgreSQL `synchronous_commit=on`、MySQL 默认 InnoDB 事务落盘）并跨宿主机与容器网络通信；独立物理机内网低延迟 SSD 环境下绝对吞吐与延迟将更优，但各架构之间的相对收益比例具有高度参考价值。

---

## 1. 纯 RDBMS 吞吐与触发延迟基线（PostgreSQL 16 vs MySQL 8.0）

纯关系数据库嵌入式同库模式（`DirectJdbcTransport` + 进程内唤醒，零 Redis / 零 MQ），分两阶段实测：持续并发突发吞吐（含完整认领 + 执行 + 终态写冷表，校验 0 重复执行）与非饱和稳态触发延迟（`enqueue → execute`）：

| 数据库 | 并发抢占策略 | 压测任务数 | 并发槽位 | 总耗时 (s) | 端到端吞吐 (jobs/s) | 稳态触发 P50 (ms) | 稳态触发 P95 (ms) | 稳态触发 P99 (ms) | 稳态触发 Max (ms) | 重复执行数 |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **PostgreSQL 16** | `POSTGRES_CTE_SKIP_LOCKED` | 1000 | 16 | 22.46 | **44.5** | 13.6 | 23.4 | 37.1 | 37.1 | 0 |
| **MySQL 8.0** | `MYSQL_SKIP_LOCKED` | 1000 | 16 | 31.21 | **32.0** | 32.2 | 52.8 | 60.7 | 60.7 | 0 |

<DocShot
  src="/images/charts/bench-rdbms-baseline.png"
  alt="纯 RDBMS 嵌入式基线吞吐与触发延迟对比图"
  caption="图 1：纯 RDBMS（PostgreSQL 16 vs MySQL 8.0）端到端吞吐与稳态触发 P50 / P95 / P99 延迟对比（1,000 任务，0 重复执行）"
/>

**架构解读**：
- PostgreSQL 凭借单语句 `CTE ... FOR UPDATE OF a SKIP LOCKED ... RETURNING` 在同库高并发下兼得更高吞吐（高出约 39%）与更低稳态触发 P99（`37.1ms` vs `60.7ms`）；
- MySQL 8.0 在短事务 `READ COMMITTED + FOR UPDATE SKIP LOCKED` 保护下同样保持 `0` 重复执行与稳定吞吐，零 Redis/ZK 即足以覆盖绝大多数常规企业定时与同事务延迟负载。

---

## 2. 开启 Redis 无状态唤醒前后对比（`ateng-job-plugin-wakeup-redis`）

在真实 PostgreSQL 16 + Redis 7 双节点跨进程拓扑下（1 个独立入队节点 + 4 个跨进程 Worker 节点），分别测量 `15.0s` 空闲窗口的数据库空轮询 QPS 与 `40` 轮跨节点稀疏触发延迟：

| 唤醒模式 | 空闲期 DB 空轮询 QPS | 跨节点触发 P50 (ms) | 跨节点触发 P95 (ms) | 跨节点触发 P99 (ms) | 跨节点触发 Max (ms) |
| :--- | ---: | ---: | ---: | ---: | ---: |
| **纯 DB 低延迟轮询 (100ms..250ms)** | 15.19 | 46.4 | 120.5 | **181.6** | 181.6 |
| **纯 DB 默认自适应轮询 (200ms..2000ms)** | 2.13 | 163.8 | 360.7 | **376.8** | 376.8 |
| **Redis Pub/Sub 唤醒 + 15s 兜底** | 0.27 | 17.7 | 36.1 | **45.8** | 45.8 |

<DocShot
  src="/images/charts/bench-redis-wakeup.png"
  alt="Redis 无状态唤醒对比纯 DB 轮询空轮询 QPS 与延迟降幅图"
  caption="图 2：开启 Redis Pub/Sub 无状态唤醒后，空闲 DB 轮询 QPS 最高下降 98.2%，跨节点 P99 触发延迟下降 87.8%"
/>

- **数据库空轮询 QPS 降幅（对比纯 DB 低延迟轮询）**：**98.2%**（`15.19 → 0.27 QPS`）；
- **数据库空轮询 QPS 降幅（对比纯 DB 默认自适应轮询）**：**87.5%**（`2.13 → 0.27 QPS`）；
- **跨节点触发 P99 延迟降幅（对比纯 DB 默认自适应轮询）**：**87.8%**（`376.8ms → 45.8ms`）；
- **故障降级边界**：Redis 仅承载无状态 Pub/Sub 唤醒信号，不保存任何任务状态；Redis 宕机或网络抖动时自动静默降级为数据库自适应轮询，**零丢任务**（详见 [官方云原生中间件插件指南](../guide/cloud-native-plugins.md)）。

---

## 3. 跨库 `HttpPullTransport` 长轮询横向扩展曲线

单台独立进程 `ateng-job-server`（PostgreSQL 16 + Redis 7 + `HMAC_SHA256` 机器鉴权 + 非阻塞长轮询）下，横向扩展零 DB 远程 `HttpPullTransport` 执行节点（每节点 `4` 并发槽位，含 `150ms` 模拟微服务业务 I/O）的吞吐曲线、稳态跨库触发延迟与中心实时资源开销：

| 远程执行节点数 | 总并发槽位 | 压测任务数 | 集群吞吐 (jobs/s) | 相对单节点扩展倍率 | 稳态触发 P50 (ms) | 稳态触发 P95 (ms) | 稳态触发 P99 (ms) | 中心 JVM 堆占用 (MB) | 中心 JVM CPU (%) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **1** | 4 | 320 | **14.5** | 1.00x | 19.5 | 27.1 | 28.4 | 68.9 | 8.5 |
| **2** | 8 | 320 | **28.9** | **1.99x** | 11.7 | 32.0 | 40.6 | 117.3 | 9.2 |
| **4** | 16 | 320 | **39.4** | **2.72x** | 16.9 | 45.4 | 62.5 | 127.7 | 10.1 |

<DocShot
  src="/images/charts/bench-http-pull-scaling.png"
  alt="跨库 HttpPullTransport 长轮询横向扩展吞吐与中心开销图"
  caption="图 3：跨库零 DB 远程节点（1 → 2 → 4）横向扩展吞吐、稳态延迟与单台中心 JVM 堆/CPU 实测曲线"
/>

**架构解读**：
- 远程执行节点从 `1` 扩容至 `2` 时吞吐近乎线性翻倍（`1.99x`），扩容至 `4` 节点后扩展至 `2.72x`（接近单容器 PostgreSQL 强落盘基线天花板）；
- 远程节点扩大 4 倍期间，中心 `ateng-job-server` JVM 堆占用仅从 `68.9 MB` 增至 `127.7 MB`、CPU 仅从 `8.5%` 增至 `10.1%`，证明 `DeferredResult` 非阻塞长轮询 + 虚拟线程模型对调度中心的资源开销极其克制（接入方式见 [零 DB 跨库执行器与 `HttpJobClient`](../guide/remote-worker.md)）。

---

## 4. 高频日志存储对比（JDBC vs Grafana Loki vs S3/MinIO）

高频结构化日志压测场景下（40 次并发执行 × 1,000 行 = `40,000` 行结构化日志），对比 PostgreSQL 裁剪日志表、Grafana Loki 3.7（纯 JDK Structured Metadata + GZIP）与 MinIO S3（纯 JDK SigV4 热缓冷归 `.jsonl.gz`）的写入耗时、终态单执行回查延迟及主库最终残留体积：

| 日志存储后端 | 写入总行数 | 写入/归档总耗时 (ms) | 写入吞吐 (lines/s) | 单执行回查耗时 (ms) | 主库最终残留行数 | 主库日志表体积 (KB) | 对象存储压缩体积 (KB) | 架构说明 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- |
| **PostgreSQL JDBC 裁剪日志表** | 40000 | 2487.2 | **16082.5** | 16.5 | 40000 | 15208.0 | 0.0 | 全量落关系主库热表（受 Retention 周期清理） |
| **Grafana Loki 3.7 (纯 JDK Zero-SDK)** | 40000 | 3890.8 | **10280.7** | 531.9 | **0** | **0.0** | 0.0 | Structured Metadata + GZIP，主库零写入 |
| **MinIO S3 热缓冷归 (纯 JDK SigV4)** | 40000 | 4911.7 | **8143.9** | 176.7 | **0** | **24.0** | **613.8** | 热表写后即归档 `.jsonl.gz` 并清空热行（含冷解压） |

<DocShot
  src="/images/charts/bench-log-backends.png"
  alt="JDBC、Grafana Loki 3.7 与 MinIO S3 高频日志存储吞吐与压缩比对比图"
  caption="图 4：40,000 行结构化日志实测对比——Loki 主库 0 写入，MinIO S3 归档后存储体积压缩 24.8 倍"
/>

**架构解读**：
- **JDBC 裁剪日志表**：单执行回查最快（`16.5ms`），但 `40,000` 行结构化日志即占用主库约 `14.9 MB`（`15,208 KB`）表与索引空间，适合中小规模零额外中间件部署；
- **Grafana Loki 3.7（纯 JDK 零 SDK）**：写入吞吐超 `10,000 lines/s` 且对关系主库实现 **0 行 / 0 KB 写入**，适合已有 Grafana 观测栈的高频日志集群；
- **MinIO / S3 热缓冷归（纯 JDK SigV4）**：运行期借助短命热表保障多副本实时 SSE 尾看，终态立即打包为 `.jsonl.gz` 并清空主库热行——`40,000` 行日志归档后在对象存储仅占 **`613.8 KB`**（相对主库 `15,208 KB` 实现约 **24.8 倍存储压缩**），且冷对象单执行 1,000 行流式解压回查仅需 `176.7ms`。

> **M3 跨执行全文检索日志后端选型补充**：若团队除了解耦主库日志体积外，还需要跨 `JobExecution` 按关键词、级别、工作组与时间窗秒级检索历史日志，可直接在接缝三（四选一互斥）切换为 M3 新增的纯 JDK `ateng-job-plugin-log-es`（Elasticsearch 8/9 或 OpenSearch 2/3）或 `ateng-job-plugin-log-clickhouse`（ClickHouse `MergeTree`），二者同样对关系主库实现 0 写入，并自动激活控制台「日志检索」条件视图（接入与性能选型见 [官方云原生中间件插件指南](../guide/cloud-native-plugins.md)）。

---

## 一键本地复现命令

完整压测代码、Docker Compose 编排与参数文档位于仓库 [`benchmarks/`](https://github.com/atengk/ateng-job/tree/main/benchmarks) 目录（原始采集结果同步留存于 [`benchmarks/RESULTS.md`](https://github.com/atengk/ateng-job/blob/main/benchmarks/RESULTS.md)）：

```bash
# 1. 仅预览全部 4 组压测流程（不拉起容器）
bash benchmarks/run-benchmarks.sh --dry-run

# 2. 启动 5 容器基础设施并运行完整标准档压测（开启 JDK 21+ 虚拟线程）
bash benchmarks/run-benchmarks.sh --suite all --virtual-threads --output benchmarks/RESULTS.md

# 3. 快速验证档位（缩短样本量，适合开发机快速复现对拍）
bash benchmarks/run-benchmarks.sh --suite all --quick --output benchmarks/RESULTS.md
```
