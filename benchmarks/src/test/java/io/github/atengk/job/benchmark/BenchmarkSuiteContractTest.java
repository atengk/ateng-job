package io.github.atengk.job.benchmark;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 性能基准套件核心契约单元测试：覆盖百分位统计、降幅/扩展倍率、CLI 参数解析与 Markdown 报告渲染。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class BenchmarkSuiteContractTest {

    @Test
    void computesAccuratePercentilesThroughputAndRatios() {
        long[] latencyNanos = new long[100];
        for (int i = 0; i < 100; i++) {
            // 1ms .. 100ms 递增分布
            latencyNanos[i] = (i + 1L) * 1_000_000L;
        }
        // 乱序打散，验证不依赖输入预排序
        long tmp = latencyNanos[0];
        latencyNanos[0] = latencyNanos[99];
        latencyNanos[99] = tmp;

        BenchmarkMetrics.LatencyStats stats = BenchmarkMetrics.computeLatency(latencyNanos, 2_000L, 4_000_000_000L);
        assertThat(stats.sampleCount()).isEqualTo(100);
        assertThat(stats.throughputPerSec()).isCloseTo(500.0, within(0.01));
        assertThat(stats.p50Ms()).isCloseTo(50.0, within(1.0));
        assertThat(stats.p95Ms()).isCloseTo(95.0, within(1.0));
        assertThat(stats.p99Ms()).isCloseTo(99.0, within(1.0));
        assertThat(stats.maxMs()).isCloseTo(100.0, within(0.01));

        assertThat(BenchmarkMetrics.percentReduction(20.0, 1.5)).isCloseTo(92.5, within(0.01));
        assertThat(BenchmarkMetrics.percentReduction(0.0, 1.0)).isZero();
        assertThat(BenchmarkMetrics.scalingFactor(120.0, 396.0)).isCloseTo(3.3, within(0.01));
        assertThat(BenchmarkMetrics.scalingFactor(0.0, 100.0)).isZero();
    }

    @Test
    void parsesCliOptionsWithDefaultsOverridesAndRejectsInvalidSuite() {
        BenchmarkCliOptions defaults = BenchmarkCliOptions.parse(new String[0]);
        assertThat(defaults.suite()).isEqualTo(BenchmarkCliOptions.Suite.ALL);
        assertThat(defaults.quickMode()).isFalse();
        assertThat(defaults.outputPath()).isEqualTo(Path.of("RESULTS.md"));
        assertThat(defaults.virtualThreads()).isFalse();

        BenchmarkCliOptions custom = BenchmarkCliOptions.parse(new String[]{
                "--suite", "redis",
                "--quick",
                "--virtual-threads",
                "--output", "out/custom-report.md",
                "--pg-url", "jdbc:postgresql://127.0.0.1:25432/ateng_job_bench",
                "--redis-uri", "redis://127.0.0.1:26379/0",
                "--server-jar", "../ateng-job-server/target/ateng-job-server-1.0.0-SNAPSHOT.jar"
        });
        assertThat(custom.suite()).isEqualTo(BenchmarkCliOptions.Suite.REDIS);
        assertThat(custom.quickMode()).isTrue();
        assertThat(custom.virtualThreads()).isTrue();
        assertThat(custom.outputPath()).isEqualTo(Path.of("out/custom-report.md"));
        assertThat(custom.redisUri()).isEqualTo("redis://127.0.0.1:26379/0");

        assertThatThrownBy(() -> BenchmarkCliOptions.parse(new String[]{"--suite", "unknown"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown");
        assertThatThrownBy(() -> BenchmarkCliOptions.parse(new String[]{"--output"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--output");
    }

    @Test
    void rendersSelfContainedLfMarkdownReportCoveringAllFourSuitesAndEnvironmentDeclaration() {
        BenchmarkReport report = new BenchmarkReport(
                new BenchmarkReport.EnvironmentInfo(
                        "2026-12-30T08:00:00Z",
                        "Linux 6.6 (amd64)",
                        16,
                        "21.0.6",
                        true,
                        "standard",
                        "PostgreSQL 16-alpine / MySQL 8.0 / Redis 7-alpine / Grafana Loki 3.7.11 / MinIO"
                ),
                List.of(
                        new BenchmarkReport.RdbmsBaselineRow(
                                "PostgreSQL 16", "POSTGRES_CTE_SKIP_LOCKED", 2000, 16, 4.12, 485.4, 3.2, 11.4, 18.6, 26.1, 0),
                        new BenchmarkReport.RdbmsBaselineRow(
                                "MySQL 8.0", "MYSQL_SKIP_LOCKED", 2000, 16, 5.20, 384.6, 4.5, 14.2, 22.8, 31.5, 0)
                ),
                new BenchmarkReport.RedisWakeupComparison(
                        60,
                        10.0,
                        4,
                        new BenchmarkReport.RedisWakeupSample("纯 DB 低延迟轮询 (100ms..250ms)", 16.4, 85.0, 195.0, 240.0, 260.0),
                        new BenchmarkReport.RedisWakeupSample("纯 DB 默认自适应轮询 (200ms..2000ms)", 2.3, 240.0, 910.0, 1420.0, 1810.0),
                        new BenchmarkReport.RedisWakeupSample("Redis Pub/Sub 唤醒 + 15s 兜底", 0.3, 4.2, 8.9, 13.5, 22.4),
                        98.2,
                        87.0,
                        99.0
                ),
                List.of(
                        new BenchmarkReport.HttpPullScaleRow(1, 8, 1000, 210.5, 1.00, 12.1, 24.3, 35.8, 142.0, 18.5),
                        new BenchmarkReport.HttpPullScaleRow(2, 16, 1000, 388.2, 1.84, 10.4, 21.0, 32.1, 158.0, 26.4),
                        new BenchmarkReport.HttpPullScaleRow(4, 32, 1000, 612.0, 2.91, 9.8, 19.6, 30.2, 176.0, 39.2)
                ),
                List.of(
                        new BenchmarkReport.LogBackendRow("PostgreSQL JDBC 裁剪日志表", 50000, 1840.0, 27173.9, 14.2, 50000, 12800.0, 0.0, "直写主库热表"),
                        new BenchmarkReport.LogBackendRow("Grafana Loki 3.7 (纯 JDK Zero-SDK)", 50000, 1120.0, 44642.9, 38.5, 0, 0.0, 0.0, "Structured Metadata + GZIP"),
                        new BenchmarkReport.LogBackendRow("MinIO S3 热缓冷归 (纯 JDK SigV4)", 50000, 2190.0, 22831.1, 26.7, 0, 16.0, 980.0, "终态 .jsonl.gz 归档并清理热表")
                )
        );

        String markdown = BenchmarkReportRenderer.render(report);
        assertThat(markdown)
                .doesNotContain("\r")
                .doesNotContain("NaN")
                .doesNotContain("Infinity")
                .contains("硬件与容器环境声明")
                .contains("1. 纯 RDBMS 吞吐与触发延迟基线")
                .contains("PostgreSQL 16")
                .contains("MySQL 8.0")
                .contains("2. 开启 Redis 无状态唤醒前后对比")
                .contains("98.2%")
                .contains("87.0%")
                .contains("3. 跨库 HttpPullTransport 长轮询横向扩展曲线")
                .contains("2.91x")
                .contains("4. 高频日志存储对比（JDBC vs Grafana Loki vs S3/MinIO）")
                .contains("50000")
                .contains("bash benchmarks/run-benchmarks.sh");
    }
}
