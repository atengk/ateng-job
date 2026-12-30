# AtengJob 公开可复现性能基准报告

> **场景痛点**：团队在决定“先用纯数据库嵌入式起步，还是按需引入 Redis 唤醒、跨库 `HttpPullTransport` 与 Loki / S3 外置日志插件”时，最怕拍脑袋选型。本报告全部指标均由仓库内置的 `benchmarks/` 压测套件在真实 Docker 容器环境中自动化采集产出，任何开发者均可使用文末一条命令复现。

## 硬件与容器环境声明

| 维度 | 实测环境取值 |
| :--- | :--- |
| **采集时间 (UTC)** | `2026-12-30T01:19:28Z` |
| **操作系统与架构** | `Windows 11 10.0 (amd64)` |
| **JVM 可用逻辑核数** | `12 vCPU` |
| **JDK 运行版本** | `Java 21.0.11` |
| **虚拟线程开关** | `true` |
| **压测档位** | `standard` |
| **容器基础设施栈** | PostgreSQL 16-alpine / MySQL 8.0.40 / Redis 7-alpine / Grafana Loki 3.7.11 / MinIO (Docker Compose) |

## 1. 纯 RDBMS 吞吐与触发延迟基线（PostgreSQL 16 vs MySQL 8.0）

纯关系数据库嵌入式同库模式（`DirectJdbcTransport` + 进程内唤醒，零 Redis / 零 MQ），分两阶段实测：持续并发突发吞吐（含完整认领 + 执行 + 终态写冷表，校验 0 重复执行）与非饱和稳态触发延迟（`enqueue → execute`）：

| 数据库 | 并发抢占策略 | 压测任务数 | 并发槽位 | 总耗时 (s) | 端到端吞吐 (jobs/s) | 稳态触发 P50 (ms) | 稳态触发 P95 (ms) | 稳态触发 P99 (ms) | 稳态触发 Max (ms) | 重复执行数 |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **PostgreSQL 16** | `POSTGRES_CTE_SKIP_LOCKED` | 1000 | 16 | 22.46 | **44.5** | 13.6 | 23.4 | 37.1 | 37.1 | 0 |
| **MySQL 8.0** | `MYSQL_SKIP_LOCKED` | 1000 | 16 | 31.21 | **32.0** | 32.2 | 52.8 | 60.7 | 60.7 | 0 |

## 2. 开启 Redis 无状态唤醒前后对比（`ateng-job-plugin-wakeup-redis`）

在真实 PostgreSQL 16 + Redis 7 双节点跨进程拓扑下（独立入队节点 + 4 个远端 Worker 节点），分别测量 15.0s 空闲窗口的数据库空轮询 QPS 与 40 轮跨节点稀疏触发延迟：

| 唤醒模式 | 空闲期 DB 空轮询 QPS | 跨节点触发 P50 (ms) | 跨节点触发 P95 (ms) | 跨节点触发 P99 (ms) | 跨节点触发 Max (ms) |
| :--- | ---: | ---: | ---: | ---: | ---: |
| **纯 DB 低延迟轮询 (100ms..250ms)** | 15.19 | 46.4 | 120.5 | **181.6** | 181.6 |
| **纯 DB 默认自适应轮询 (200ms..2000ms)** | 2.13 | 163.8 | 360.7 | **376.8** | 376.8 |
| **Redis Pub/Sub 唤醒 + 15s 兜底** | 0.27 | 17.7 | 36.1 | **45.8** | 45.8 |

- **数据库空轮询 QPS 降幅（对比纯 DB 低延迟轮询）**：**98.2%**
- **数据库空轮询 QPS 降幅（对比纯 DB 默认自适应轮询）**：**87.5%**
- **跨节点触发 P99 延迟降幅（对比纯 DB 默认自适应轮询）**：**87.8%**
- **故障降级边界**：Redis 仅承载无状态 Pub/Sub 唤醒信号，不保存任何任务状态；Redis 不可达时自动静默降级为数据库自适应轮询，零丢任务。

## 3. 跨库 HttpPullTransport 长轮询横向扩展曲线

单台独立进程 `ateng-job-server`（PostgreSQL 16 + Redis 7 + `HMAC_SHA256` 机器鉴权 + 非阻塞长轮询）下，横向扩展零 DB 远程 `HttpPullTransport` 执行节点（含 150ms 模拟微服务业务 I/O）的吞吐曲线、稳态跨库触发延迟与中心实时资源开销：

| 远程执行节点数 | 总并发槽位 | 压测任务数 | 集群吞吐 (jobs/s) | 相对单节点扩展倍率 | 稳态触发 P50 (ms) | 稳态触发 P95 (ms) | 稳态触发 P99 (ms) | 中心 JVM 堆占用 (MB) | 中心 JVM CPU (%) |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **1** | 4 | 320 | **14.5** | 1.00x | 19.5 | 27.1 | 28.4 | 68.9 | 8.5 |
| **2** | 8 | 320 | **28.9** | 1.99x | 11.7 | 32.0 | 40.6 | 117.3 | 9.2 |
| **4** | 16 | 320 | **39.4** | 2.72x | 16.9 | 45.4 | 62.5 | 127.7 | 10.1 |

## 4. 高频日志存储对比（JDBC vs Grafana Loki vs S3/MinIO）

高频结构化日志压测场景下，对比 PostgreSQL 裁剪日志表、Grafana Loki 3.7（纯 JDK Structured Metadata + GZIP）与 MinIO S3（纯 JDK SigV4 热缓冷归 `.jsonl.gz`）的写入吞吐、终态单执行回查延迟及主库最终残留体积：

| 日志存储后端 | 写入总行数 | 写入/归档总耗时 (ms) | 写入吞吐 (lines/s) | 单执行回查耗时 (ms) | 主库最终残留行数 | 主库日志表体积 (KB) | 对象存储压缩体积 (KB) | 架构说明 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- |
| **PostgreSQL JDBC 裁剪日志表** | 40000 | 2487.2 | **16082.5** | 16.5 | 40000 | 15208.0 | 0.0 | 全量落关系主库热表（受 Retention 周期清理） |
| **Grafana Loki 3.7 (纯 JDK Zero-SDK)** | 40000 | 3890.8 | **10280.7** | 531.9 | 0 | 0.0 | 0.0 | Structured Metadata + GZIP，主库零写入 |
| **MinIO S3 热缓冷归 (纯 JDK SigV4)** | 40000 | 4911.7 | **8143.9** | 176.7 | 0 | 24.0 | 613.8 | 热表写后即归档 .jsonl.gz 并清空热行（含冷解压） |

## 一键复现命令

```bash
# 预览全套 4 组压测流程（不拉起容器）
bash benchmarks/run-benchmarks.sh --dry-run

# 启动 Docker 基础设施并运行完整 4 组压测，自动生成 benchmarks/RESULTS.md
bash benchmarks/run-benchmarks.sh --suite all --output benchmarks/RESULTS.md

# 快速档位验证（缩短压测样本量，适合 CI 或开发机快速对拍）
bash benchmarks/run-benchmarks.sh --suite all --quick --output benchmarks/RESULTS.md
```
