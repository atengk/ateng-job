# AtengJob 公开可复现性能基准套件（`benchmarks/`）

> **场景痛点**：任务调度架构选型中，开发者与架构师需要透明、可复现的真实量化数据来判断「纯 RDBMS 嵌入式基线吞吐上限」「引入 Redis 无状态唤醒带来的 DB 降载与 P99 收益」「跨库 HTTP 长轮询远程节点水平扩展曲线」以及「高频日志外置至 Loki / S3 后的主库减负效果」。本套件提供一键 Docker 基础设施与纯 Java 压测 Runner，直接产出结构化 Markdown 基准报告。

---

## 1. 四组核心压测矩阵

| 套件标识 (`--suite`) | 对比对象 | 核心量化指标 |
| :--- | :--- | :--- |
| **`rdbms`** | PostgreSQL 16（`POSTGRES_CTE_SKIP_LOCKED`）vs MySQL 8.0（`MYSQL_SKIP_LOCKED`） | 端到端吞吐（`jobs/s`）、触发延迟 P50 / P95 / P99 / Max（ms）、重复执行数（必须为 `0`） |
| **`redis`** | 纯 DB 低延迟轮询（`100ms..250ms`）/ 纯 DB 默认自适应轮询（`200ms..2000ms`）vs `ateng-job-plugin-wakeup-redis`（`Lettuce` Pub/Sub + `15s` 兜底） | 空闲窗口 DB 空轮询 QPS 及降幅（%）、跨节点稀疏触发 P50 / P95 / P99 及降幅（%） |
| **`http-pull`** | 独立进程 `ateng-job-server`（PG 16 + Redis 7 + `HMAC_SHA256`）挂载 `1` / `2` / `4` 个零 DB 远程 `HttpPullTransport` 节点 | 集群吞吐（`jobs/s`）、相对单节点扩展倍率（`x`）、触发延迟分布、中心 JVM 堆占用（MB）与 CPU（%） |
| **`logs`** | PostgreSQL JDBC 裁剪日志表 vs Grafana Loki 3.7（纯 JDK Zero-SDK）vs MinIO S3（纯 JDK SigV4 热缓冷归） | 写入/归档总耗时（ms）与吞吐（`lines/s`）、单执行全量回查耗时（ms）、主库残留行数与表体积（KB）、S3 压缩体积（KB） |

---

## 2. 一键复现最小命令

前置条件：本机已安装 JDK 17+（推荐 JDK 21）与 Docker（支持 `docker compose`）。

```bash
# 1. 仅预览压测步骤与目标参数（不拉起容器）
bash benchmarks/run-benchmarks.sh --dry-run

# 2. 一键拉起基础设施并运行全部 4 组标准档压测，输出 benchmarks/RESULTS.md（结束后自动清理容器）
bash benchmarks/run-benchmarks.sh --suite all --output benchmarks/RESULTS.md

# 3. 快速验证档位（缩短样本量，适合开发机快速复现对拍）
bash benchmarks/run-benchmarks.sh --suite all --quick --output benchmarks/RESULTS.md

# 4. 仅运行单个套件并开启 JDK 21+ 虚拟线程模式
bash benchmarks/run-benchmarks.sh --suite redis --virtual-threads
```

---

## 3. 参数与环境变量说明

### 命令行选项

| 选项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `--suite <name>` | `all` | 执行范围：`all` \| `rdbms` \| `redis` \| `http-pull` \| `logs` |
| `--quick` | `false` | 缩减压测任务量与空闲采样窗口，快速跑通全链路对拍 |
| `--virtual-threads` | `false` | 启用 JDK 21/25 虚拟线程执行器模式（同步透传至中心进程与工作节点） |
| `--output <path>` | `benchmarks/RESULTS.md` | 结构化 Markdown 基准报告落盘路径 |
| `--skip-compose` | `false` | 跳过内置 Docker Compose 启停，直接复用外部既有压测环境 |
| `--keep-infra` | `false` | 压测结束后保留 Docker 容器以便查看数据库表体积或 MinIO 对象 |
| `--skip-build` | `false` | 跳过前置 Maven 本地快照与 `ateng-job-server` Fat Jar 打包 |
| `--dry-run` | `false` | 打印执行计划后直接退出 |

### 端口与凭据占位环境变量（默认值避免干扰本地开发端口）

| 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `BENCH_PG_PORT` / `BENCH_PG_USER` / `BENCH_PG_PASSWORD` | `25432` / `ateng_bench` / `YOUR_BENCH_PG_PASSWORD` | PostgreSQL 16 压测实例端口与占位凭据 |
| `BENCH_MYSQL_PORT` / `BENCH_MYSQL_USER` / `BENCH_MYSQL_PASSWORD` | `23306` / `ateng_bench` / `YOUR_BENCH_MYSQL_PASSWORD` | MySQL 8.0 压测实例端口与占位凭据 |
| `BENCH_REDIS_PORT` | `26379` | Redis 7 无状态唤醒压测实例端口 |
| `BENCH_LOKI_PORT` | `23100` | Grafana Loki 3.7 压测实例端口 |
| `BENCH_MINIO_PORT` / `BENCH_MINIO_USER` / `BENCH_MINIO_PASSWORD` | `29000` / `YOUR_BENCH_MINIO_USER` / `YOUR_BENCH_MINIO_PASSWORD` | MinIO S3 压测实例端口与占位凭据 |
| `BENCH_SERVER_PORT` | `28080` | Suite 3 独立进程 `ateng-job-server` 监听端口 |

---

## 4. 预期输出形态

执行完毕后将在目标路径生成 UTF-8 无 BOM + LF 的结构化 Markdown 报告（参见最新公开实测结果 [RESULTS.md](./RESULTS.md)），同时完整同步至官方文档站 [公开性能基准报告](../website/docs/reference/benchmarks.md)。报告固定包含：

1. **硬件与容器环境声明**：UTC 采集时间、操作系统与架构、逻辑核数、JDK 版本、虚拟线程状态、档位与容器镜像栈；
2. **4 组完整量化对比表格**：全部采用实测数值与真实 SQL/HTTP 统计结果，零估算占位；
3. **一键复现命令区块**：确保任意第三方开箱重跑验证。
