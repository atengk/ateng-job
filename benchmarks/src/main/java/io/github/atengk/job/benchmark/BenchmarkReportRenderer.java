package io.github.atengk.job.benchmark;

import java.util.Locale;
import java.util.Objects;

/**
 * 性能基准报告 Markdown 渲染器：生成 UTF-8 无 BOM、严格 LF 换行、自包含可读的公开压测报告。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class BenchmarkReportRenderer {

    private BenchmarkReportRenderer() {
    }

    /**
     * 将结构化基准测试结果渲染为公开 Markdown 报告。
     *
     * @param report 基准报告数据模型
     * @return 严格 LF 换行的 Markdown 正文
     */
    public static String render(BenchmarkReport report) {
        Objects.requireNonNull(report, "report 不能为空");
        Objects.requireNonNull(report.environment(), "environment 不能为空");

        StringBuilder sb = new StringBuilder(4096);
        BenchmarkReport.EnvironmentInfo env = report.environment();

        sb.append("# AtengJob 公开可复现性能基准报告\n\n");
        sb.append("> **场景痛点**：团队在决定“先用纯数据库嵌入式起步，还是按需引入 Redis 唤醒、跨库 `HttpPullTransport` 与 Loki / S3 外置日志插件”时，最怕拍脑袋选型。本报告全部指标均由仓库内置的 `benchmarks/` 压测套件在真实 Docker 容器环境中自动化采集产出，任何开发者均可使用文末一条命令复现。\n\n");

        // 0. 硬件与容器环境声明
        sb.append("## 硬件与容器环境声明\n\n");
        sb.append("| 维度 | 实测环境取值 |\n");
        sb.append("| :--- | :--- |\n");
        sb.append("| **采集时间 (UTC)** | `").append(env.executedAtUtc()).append("` |\n");
        sb.append("| **操作系统与架构** | `").append(env.osAndArch()).append("` |\n");
        sb.append("| **JVM 可用逻辑核数** | `").append(env.availableProcessors()).append(" vCPU` |\n");
        sb.append("| **JDK 运行版本** | `Java ").append(env.javaVersion()).append("` |\n");
        sb.append("| **虚拟线程开关** | `").append(env.virtualThreads()).append("` |\n");
        sb.append("| **压测档位** | `").append(env.workloadProfile()).append("` |\n");
        sb.append("| **容器基础设施栈** | ").append(env.containerStack()).append(" |\n\n");

        // 1. 纯 RDBMS 吞吐与触发延迟基线
        sb.append("## 1. 纯 RDBMS 吞吐与触发延迟基线（PostgreSQL 16 vs MySQL 8.0）\n\n");
        if (report.rdbmsBaselines() != null && !report.rdbmsBaselines().isEmpty()) {
            sb.append("纯关系数据库嵌入式同库模式（`DirectJdbcTransport` + 进程内唤醒，零 Redis / 零 MQ），分两阶段实测：持续并发突发吞吐（含完整认领 + 执行 + 终态写冷表，校验 0 重复执行）与非饱和稳态触发延迟（`enqueue → execute`）：\n\n");
            sb.append("| 数据库 | 并发抢占策略 | 压测任务数 | 并发槽位 | 总耗时 (s) | 端到端吞吐 (jobs/s) | 稳态触发 P50 (ms) | 稳态触发 P95 (ms) | 稳态触发 P99 (ms) | 稳态触发 Max (ms) | 重复执行数 |\n");
            sb.append("| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
            for (BenchmarkReport.RdbmsBaselineRow row : report.rdbmsBaselines()) {
                sb.append("| **").append(row.database()).append("** | `")
                        .append(row.claimStrategy()).append("` | ")
                        .append(row.jobCount()).append(" | ")
                        .append(row.workerConcurrency()).append(" | ")
                        .append(fmt2(row.elapsedSec())).append(" | **")
                        .append(fmt1(row.throughputJobsPerSec())).append("** | ")
                        .append(fmt1(row.p50Ms())).append(" | ")
                        .append(fmt1(row.p95Ms())).append(" | ")
                        .append(fmt1(row.p99Ms())).append(" | ")
                        .append(fmt1(row.maxMs())).append(" | ")
                        .append(row.duplicateExecutions()).append(" |\n");
            }
            sb.append("\n");
        } else {
            sb.append("_本次未运行纯 RDBMS 基线套件。_\n\n");
        }

        // 2. 开启 Redis 无状态唤醒前后对比
        sb.append("## 2. 开启 Redis 无状态唤醒前后对比（`ateng-job-plugin-wakeup-redis`）\n\n");
        if (report.redisWakeup() != null) {
            BenchmarkReport.RedisWakeupComparison cmp = report.redisWakeup();
            sb.append("在真实 PostgreSQL 16 + Redis 7 双节点跨进程拓扑下（独立入队节点 + ")
                    .append(cmp.workerNodes())
                    .append(" 个远端 Worker 节点），分别测量 ")
                    .append(fmt1(cmp.idleWindowSec()))
                    .append("s 空闲窗口的数据库空轮询 QPS 与 ")
                    .append(cmp.triggerRounds())
                    .append(" 轮跨节点稀疏触发延迟：\n\n");
            sb.append("| 唤醒模式 | 空闲期 DB 空轮询 QPS | 跨节点触发 P50 (ms) | 跨节点触发 P95 (ms) | 跨节点触发 P99 (ms) | 跨节点触发 Max (ms) |\n");
            sb.append("| :--- | ---: | ---: | ---: | ---: | ---: |\n");
            appendRedisSampleRow(sb, cmp.dbLowLatencyPolling());
            appendRedisSampleRow(sb, cmp.dbDefaultAdaptivePolling());
            appendRedisSampleRow(sb, cmp.redisWakeupEnabled());
            sb.append("\n");
            sb.append("- **数据库空轮询 QPS 降幅（对比纯 DB 低延迟轮询）**：**").append(fmt1(cmp.idlePollQpsReductionVsLowLatencyPct())).append("%**\n");
            sb.append("- **数据库空轮询 QPS 降幅（对比纯 DB 默认自适应轮询）**：**").append(fmt1(cmp.idlePollQpsReductionVsDefaultPct())).append("%**\n");
            sb.append("- **跨节点触发 P99 延迟降幅（对比纯 DB 默认自适应轮询）**：**").append(fmt1(cmp.p99LatencyReductionVsDefaultPct())).append("%**\n");
            sb.append("- **故障降级边界**：Redis 仅承载无状态 Pub/Sub 唤醒信号，不保存任何任务状态；Redis 不可达时自动静默降级为数据库自适应轮询，零丢任务。\n\n");
        } else {
            sb.append("_本次未运行 Redis 唤醒对比套件。_\n\n");
        }

        // 3. 跨库 HttpPullTransport 长轮询横向扩展曲线
        sb.append("## 3. 跨库 HttpPullTransport 长轮询横向扩展曲线\n\n");
        if (report.httpPullScaling() != null && !report.httpPullScaling().isEmpty()) {
            sb.append("单台独立进程 `ateng-job-server`（PostgreSQL 16 + Redis 7 + `HMAC_SHA256` 机器鉴权 + 非阻塞长轮询）下，横向扩展零 DB 远程 `HttpPullTransport` 执行节点（含 150ms 模拟微服务业务 I/O）的吞吐曲线、稳态跨库触发延迟与中心实时资源开销：\n\n");
            sb.append("| 远程执行节点数 | 总并发槽位 | 压测任务数 | 集群吞吐 (jobs/s) | 相对单节点扩展倍率 | 稳态触发 P50 (ms) | 稳态触发 P95 (ms) | 稳态触发 P99 (ms) | 中心 JVM 堆占用 (MB) | 中心 JVM CPU (%) |\n");
            sb.append("| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
            for (BenchmarkReport.HttpPullScaleRow row : report.httpPullScaling()) {
                sb.append("| **").append(row.remoteWorkerNodes()).append("** | ")
                        .append(row.totalWorkerSlots()).append(" | ")
                        .append(row.jobCount()).append(" | **")
                        .append(fmt1(row.throughputJobsPerSec())).append("** | ")
                        .append(fmt2(row.scalingFactor())).append("x | ")
                        .append(fmt1(row.p50Ms())).append(" | ")
                        .append(fmt1(row.p95Ms())).append(" | ")
                        .append(fmt1(row.p99Ms())).append(" | ")
                        .append(fmt1(row.serverHeapUsedMb())).append(" | ")
                        .append(fmt1(row.serverCpuPercent())).append(" |\n");
            }
            sb.append("\n");
        } else {
            sb.append("_本次未运行跨库 HttpPullTransport 水平扩展套件。_\n\n");
        }

        // 4. 高频日志存储对比
        sb.append("## 4. 高频日志存储对比（JDBC vs Grafana Loki vs S3/MinIO）\n\n");
        if (report.logBackends() != null && !report.logBackends().isEmpty()) {
            sb.append("高频结构化日志压测场景下，对比 PostgreSQL 裁剪日志表、Grafana Loki 3.7（纯 JDK Structured Metadata + GZIP）与 MinIO S3（纯 JDK SigV4 热缓冷归 `.jsonl.gz`）的写入吞吐、终态单执行回查延迟及主库最终残留体积：\n\n");
            sb.append("| 日志存储后端 | 写入总行数 | 写入/归档总耗时 (ms) | 写入吞吐 (lines/s) | 单执行回查耗时 (ms) | 主库最终残留行数 | 主库日志表体积 (KB) | 对象存储压缩体积 (KB) | 架构说明 |\n");
            sb.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- |\n");
            for (BenchmarkReport.LogBackendRow row : report.logBackends()) {
                sb.append("| **").append(row.backendName()).append("** | ")
                        .append(row.totalLines()).append(" | ")
                        .append(fmt1(row.writeElapsedMs())).append(" | **")
                        .append(fmt1(row.writeLinesPerSec())).append("** | ")
                        .append(fmt1(row.querySingleExecutionMs())).append(" | ")
                        .append(row.remainingDbLogRows()).append(" | ")
                        .append(fmt1(row.remainingDbTableKb())).append(" | ")
                        .append(fmt1(row.objectStorageKb())).append(" | ")
                        .append(row.notes()).append(" |\n");
            }
            sb.append("\n");
        } else {
            sb.append("_本次未运行高频日志存储对比套件。_\n\n");
        }

        // 5. 一键复现命令
        sb.append("## 一键复现命令\n\n");
        sb.append("```bash\n");
        sb.append("# 预览全套 4 组压测流程（不拉起容器）\n");
        sb.append("bash benchmarks/run-benchmarks.sh --dry-run\n\n");
        sb.append("# 启动 Docker 基础设施并运行完整 4 组压测，自动生成 benchmarks/RESULTS.md\n");
        sb.append("bash benchmarks/run-benchmarks.sh --suite all --output benchmarks/RESULTS.md\n\n");
        sb.append("# 快速档位验证（缩短压测样本量，适合 CI 或开发机快速对拍）\n");
        sb.append("bash benchmarks/run-benchmarks.sh --suite all --quick --output benchmarks/RESULTS.md\n");
        sb.append("```\n");

        return sb.toString().replace("\r\n", "\n").replace("\r", "\n");
    }

    private static void appendRedisSampleRow(StringBuilder sb, BenchmarkReport.RedisWakeupSample sample) {
        sb.append("| **").append(sample.modeLabel()).append("** | ")
                .append(fmt2(sample.idlePollQps())).append(" | ")
                .append(fmt1(sample.p50Ms())).append(" | ")
                .append(fmt1(sample.p95Ms())).append(" | **")
                .append(fmt1(sample.p99Ms())).append("** | ")
                .append(fmt1(sample.maxMs())).append(" |\n");
    }

    private static String fmt1(double value) {
        return String.format(Locale.ROOT, "%.1f", sanitize(value));
    }

    private static String fmt2(double value) {
        return String.format(Locale.ROOT, "%.2f", sanitize(value));
    }

    private static double sanitize(double value) {
        return Double.isFinite(value) ? value : 0.0;
    }
}
