package io.github.atengk.job.benchmark;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * {@code ateng-job} 公开可复现性能基准测试主入口。
 *
 * <p>按命令行参数顺序执行选定的基准套件，并将包含硬件/容器声明与 4 组完整量化指标的 Markdown 报告
 * 以 UTF-8 无 BOM + LF 换行写入目标路径。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class AtengJobBenchmarkRunner {

    private AtengJobBenchmarkRunner() {
    }

    public static void main(String[] args) throws Exception {
        BenchmarkCliOptions options = BenchmarkCliOptions.parse(args);
        System.out.println("=== AtengJob 可复现性能基准测试启动 ===");
        System.out.println("suite=" + options.suite()
                + ", quickMode=" + options.quickMode()
                + ", virtualThreads=" + options.virtualThreads()
                + ", output=" + options.outputPath());

        List<BenchmarkReport.RdbmsBaselineRow> rdbmsRows = List.of();
        BenchmarkReport.RedisWakeupComparison redisComparison = null;
        List<BenchmarkReport.HttpPullScaleRow> httpPullRows = List.of();
        List<BenchmarkReport.LogBackendRow> logRows = List.of();

        BenchmarkCliOptions.Suite suite = options.suite();
        if (suite == BenchmarkCliOptions.Suite.ALL || suite == BenchmarkCliOptions.Suite.RDBMS) {
            System.out.println("\n--- [1/4] 执行纯 RDBMS 基线压测（PostgreSQL 16 vs MySQL 8.0） ---");
            rdbmsRows = RdbmsBaselineBenchmark.run(options);
        }
        if (suite == BenchmarkCliOptions.Suite.ALL || suite == BenchmarkCliOptions.Suite.REDIS) {
            System.out.println("\n--- [2/4] 执行 Redis 无状态唤醒对比压测 ---");
            redisComparison = RedisWakeupBenchmark.run(options);
        }
        if (suite == BenchmarkCliOptions.Suite.ALL || suite == BenchmarkCliOptions.Suite.HTTP_PULL) {
            System.out.println("\n--- [3/4] 执行跨库 HttpPullTransport 长轮询横向扩展压测 ---");
            httpPullRows = HttpPullScalingBenchmark.run(options);
        }
        if (suite == BenchmarkCliOptions.Suite.ALL || suite == BenchmarkCliOptions.Suite.LOGS) {
            System.out.println("\n--- [4/4] 执行高频日志存储对比压测（JDBC vs Loki vs S3/MinIO） ---");
            logRows = LogBackendBenchmark.run(options);
        }

        BenchmarkReport.EnvironmentInfo envInfo = new BenchmarkReport.EnvironmentInfo(
                Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
                System.getProperty("os.name") + " " + System.getProperty("os.version")
                        + " (" + System.getProperty("os.arch") + ")",
                Runtime.getRuntime().availableProcessors(),
                System.getProperty("java.version"),
                options.virtualThreads(),
                options.quickMode() ? "quick" : "standard",
                "PostgreSQL 16-alpine / MySQL 8.0.40 / Redis 7-alpine / Grafana Loki 3.7.11 / MinIO (Docker Compose)"
        );

        BenchmarkReport report = new BenchmarkReport(envInfo, rdbmsRows, redisComparison, httpPullRows, logRows);
        String markdown = BenchmarkReportRenderer.render(report);

        Path output = options.outputPath().toAbsolutePath().normalize();
        Path parent = output.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(output, markdown, StandardCharsets.UTF_8);
        System.out.println("\n[OK] 基准测试全部完成，已写入 Markdown 报告: " + output);
    }
}
