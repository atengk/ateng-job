package io.github.atengk.job.benchmark;

import com.zaxxer.hikari.HikariDataSource;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.plugin.log.loki.LokiJobLogStore;
import io.github.atengk.job.plugin.log.loki.LokiLogStoreConfig;
import io.github.atengk.job.plugin.log.s3.AwsSigV4Signer;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.log.s3.S3LogStoreConfig;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 第 4 组压测：高频日志场景下 JDBC 裁剪日志表 vs Grafana Loki 3.7 vs MinIO S3 热缓冷归对比。
 *
 * <p>在同等高频结构化日志负载（多执行并发攒批写入）下，真实量化三种接缝三存储后端的写入耗时、吞吐、
 * 单执行全量回查耗时、PostgreSQL 主库 {@code ateng_job_execution_log} 残留行数/物理占用体积，
 * 以及 MinIO 对象存储 {@code .jsonl.gz} 实际压缩体积。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class LogBackendBenchmark {

    // =========================================================================
    // 常量与对外入口（三类日志后端串联对比）
    // =========================================================================

    private static final int BATCH_SIZE = 100;
    private static final int WRITER_THREADS = 4;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private LogBackendBenchmark() {
    }

    static List<BenchmarkReport.LogBackendRow> run(BenchmarkCliOptions options) throws Exception {
        int executionCount = options.quickMode() ? 15 : 40;
        int linesPerExecution = options.quickMode() ? 500 : 1_000;
        long totalLines = (long) executionCount * linesPerExecution;

        try (HikariDataSource ds = BenchmarkInfraSupport.createDataSource(
                "bench-logs-pg", options.pgUrl(), options.pgUser(), options.pgPassword(), 32)) {
            SqlDialect dialect = BenchmarkInfraSupport.migrateAndResetTables(ds);
            ConnectionProvider cp = BenchmarkInfraSupport.connectionProvider(ds);

            List<BenchmarkReport.LogBackendRow> rows = new ArrayList<>(3);
            rows.add(runJdbcBenchmark(ds, cp, dialect, executionCount, linesPerExecution, totalLines));
            rows.add(runLokiBenchmark(ds, options, executionCount, linesPerExecution, totalLines));
            rows.add(runS3Benchmark(ds, cp, dialect, options, executionCount, linesPerExecution, totalLines));
            return rows;
        }
    }

    // =========================================================================
    // 分后端独立压测实现（JDBC / Grafana Loki / MinIO S3 热缓冷归）
    // =========================================================================

    private static BenchmarkReport.LogBackendRow runJdbcBenchmark(HikariDataSource ds,
                                                                  ConnectionProvider cp,
                                                                  SqlDialect dialect,
                                                                  int executionCount,
                                                                  int linesPerExecution,
                                                                  long totalLines) throws Exception {
        resetLogTableAndVacuum(ds);
        JdbcJobLogStore jdbcLogStore = new JdbcJobLogStore(cp, dialect);
        List<String> execIds = generateExecutionIds(executionCount);
        long baseTimeMs = System.currentTimeMillis();

        long startNanos = System.nanoTime();
        writeLogsConcurrently(jdbcLogStore, execIds, linesPerExecution, baseTimeMs);
        long writeElapsedNanos = System.nanoTime() - startNanos;

        // 测量单次执行全量日志分页回查耗时
        String probeExecId = execIds.get(0);
        long qStart = System.nanoTime();
        List<ExecutionLogEntry> queried = queryAllLogs(jdbcLogStore, probeExecId, linesPerExecution);
        long queryElapsedNanos = System.nanoTime() - qStart;
        if (queried.size() != linesPerExecution) {
            throw new IllegalStateException("JDBC 日志回查行数不匹配: actual=" + queried.size() + ", expected=" + linesPerExecution);
        }

        analyzeLogTable(ds);
        long dbRows = queryDbLogRowCount(ds);
        double dbKb = queryDbLogTableKb(ds);
        double writeMs = writeElapsedNanos / 1_000_000.0;
        double linesPerSec = totalLines / (writeElapsedNanos / 1_000_000_000.0);

        System.out.printf(
                "[Suite 4][JDBC] lines=%d, write=%.1fms (%.1f lines/s), query1k=%.1fms, dbRows=%d, dbTable=%.1fKB%n",
                totalLines, writeMs, linesPerSec, queryElapsedNanos / 1_000_000.0, dbRows, dbKb);

        return new BenchmarkReport.LogBackendRow(
                "PostgreSQL JDBC 裁剪日志表",
                totalLines,
                writeMs,
                linesPerSec,
                queryElapsedNanos / 1_000_000.0,
                dbRows,
                dbKb,
                0.0,
                "全量落关系主库热表（受 Retention 周期清理）"
        );
    }

    private static BenchmarkReport.LogBackendRow runLokiBenchmark(HikariDataSource ds,
                                                                  BenchmarkCliOptions options,
                                                                  int executionCount,
                                                                  int linesPerExecution,
                                                                  long totalLines) throws Exception {
        resetLogTableAndVacuum(ds);
        LokiLogStoreConfig config = LokiLogStoreConfig.builder()
                .endpoint(options.lokiEndpoint())
                .serviceLabel("ateng-job-bench")
                .defaultWorkerGroup("bench-logs")
                .gzipEnabled(true)
                .websocketTailEnabled(false)
                .requestTimeout(Duration.ofSeconds(30))
                .build();

        List<String> execIds = generateExecutionIds(executionCount);
        long baseTimeMs = System.currentTimeMillis();

        try (LokiJobLogStore lokiLogStore = new LokiJobLogStore(config)) {
            long startNanos = System.nanoTime();
            writeLogsConcurrently(lokiLogStore, execIds, linesPerExecution, baseTimeMs);
            long writeElapsedNanos = System.nanoTime() - startNanos;

            // 等待 Loki 内存 ingester 可查询（通常 <200ms），再测稳态单执行全量回查耗时
            String probeExecId = execIds.get(0);
            BenchmarkInfraSupport.waitUntil(
                    () -> !lokiLogStore.query(probeExecId, 1, 0L, 10).isEmpty(),
                    Duration.ofSeconds(15),
                    "Loki 写入日志可见");

            long qStart = System.nanoTime();
            List<ExecutionLogEntry> queried = queryAllLogs(lokiLogStore, probeExecId, linesPerExecution);
            long queryElapsedNanos = System.nanoTime() - qStart;
            if (queried.size() != linesPerExecution) {
                throw new IllegalStateException("Loki 日志回查行数不匹配: actual=" + queried.size() + ", expected=" + linesPerExecution);
            }

            long dbRows = queryDbLogRowCount(ds);
            double dbKb = 0.0; // Loki 完全不写入主库日志表
            double writeMs = writeElapsedNanos / 1_000_000.0;
            double linesPerSec = totalLines / (writeElapsedNanos / 1_000_000_000.0);

            System.out.printf(
                    "[Suite 4][Loki] lines=%d, write=%.1fms (%.1f lines/s), query1k=%.1fms, dbRows=%d, dbTable=0.0KB%n",
                    totalLines, writeMs, linesPerSec, queryElapsedNanos / 1_000_000.0, dbRows);

            return new BenchmarkReport.LogBackendRow(
                    "Grafana Loki 3.7 (纯 JDK Zero-SDK)",
                    totalLines,
                    writeMs,
                    linesPerSec,
                    queryElapsedNanos / 1_000_000.0,
                    dbRows,
                    dbKb,
                    0.0,
                    "Structured Metadata + GZIP，主库零写入"
            );
        }
    }

    private static BenchmarkReport.LogBackendRow runS3Benchmark(HikariDataSource ds,
                                                                ConnectionProvider cp,
                                                                SqlDialect dialect,
                                                                BenchmarkCliOptions options,
                                                                int executionCount,
                                                                int linesPerExecution,
                                                                long totalLines) throws Exception {
        BenchmarkInfraSupport.clearAllRuntimeTables(ds);
        resetLogTableAndVacuum(ds);

        List<String> execIds = generateExecutionIds(executionCount);
        long baseTimeMs = System.currentTimeMillis();
        // 写入对应终态执行元数据行，使 S3JobLogStore 按生产真实路径确定 UTC 分区键与归档清理
        seedTerminalExecutionRows(ds, execIds, baseTimeMs);

        S3LogStoreConfig s3Config = S3LogStoreConfig.builder()
                .endpoint(options.minioEndpoint())
                .region("us-east-1")
                .bucket(options.minioBucket())
                .keyPrefix("bench-" + baseTimeMs)
                .accessKey(options.minioAccessKey())
                .secretKey(options.minioSecretKey())
                .addressingStyle(S3LogStoreConfig.AddressingStyle.PATH_STYLE)
                .autoCreateBucket(true)
                .asyncArchiveEnabled(false)
                .segmentArchiveThreshold(0)
                .archiveGracePeriod(Duration.ZERO)
                .build();

        try (S3JobLogStore s3LogStore = new S3JobLogStore(s3Config, cp, dialect, Clock.systemUTC())) {
            long startNanos = System.nanoTime();
            // 1. 写入短命热缓 + 终态并发打包 .jsonl.gz 上传 MinIO 并精确删除热表行
            writeLogsConcurrently(s3LogStore, execIds, linesPerExecution, baseTimeMs);
            archiveConcurrently(s3LogStore, execIds);
            long totalWriteAndArchiveNanos = System.nanoTime() - startNanos;

            // 2. 验证主库热表已彻底清空并回收物理页，再测冷对象流式解压回查耗时
            vacuumFullLogTable(ds);
            long dbRows = queryDbLogRowCount(ds);
            double dbKb = queryDbLogTableKb(ds);

            String probeExecId = execIds.get(0);
            long qStart = System.nanoTime();
            List<ExecutionLogEntry> queried = queryAllLogs(s3LogStore, probeExecId, linesPerExecution);
            long queryElapsedNanos = System.nanoTime() - qStart;
            if (queried.size() != linesPerExecution) {
                throw new IllegalStateException("S3 冷归档回查行数不匹配: actual=" + queried.size() + ", expected=" + linesPerExecution);
            }

            // 3. 通过真实 SigV4 HEAD 请求精确累加 MinIO 中全部 .jsonl.gz 对象字节数
            long totalS3Bytes = measureUploadedObjectBytes(s3Config, execIds, baseTimeMs);
            double s3Kb = totalS3Bytes / 1024.0;
            double writeMs = totalWriteAndArchiveNanos / 1_000_000.0;
            double linesPerSec = totalLines / (totalWriteAndArchiveNanos / 1_000_000_000.0);

            System.out.printf(
                    "[Suite 4][S3/MinIO] lines=%d, write+archive=%.1fms (%.1f lines/s), coldQuery1k=%.1fms, dbRows=%d, dbTable=%.1fKB, s3Objects=%.1fKB%n",
                    totalLines, writeMs, linesPerSec, queryElapsedNanos / 1_000_000.0, dbRows, dbKb, s3Kb);

            return new BenchmarkReport.LogBackendRow(
                    "MinIO S3 热缓冷归 (纯 JDK SigV4)",
                    totalLines,
                    writeMs,
                    linesPerSec,
                    queryElapsedNanos / 1_000_000.0,
                    dbRows,
                    dbKb,
                    s3Kb,
                    "热表写后即归档 .jsonl.gz 并清空热行（含冷解压）"
            );
        }
    }

    // =========================================================================
    // 并发写入、归档、回查与物理体积测量辅助
    // =========================================================================

    private static List<String> generateExecutionIds(int count) {
        UuidV7Generator generator = new UuidV7Generator(Clock.systemUTC());
        List<String> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ids.add(generator.generate());
        }
        return ids;
    }

    private static void writeLogsConcurrently(JobLogStore store,
                                              List<String> execIds,
                                              int linesPerExecution,
                                              long baseTimeMs) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(WRITER_THREADS);
        try {
            List<Callable<Void>> tasks = new ArrayList<>(execIds.size());
            for (int eIdx = 0; eIdx < execIds.size(); eIdx++) {
                final String execId = execIds.get(eIdx);
                final int execNum = eIdx + 1;
                tasks.add(() -> {
                    List<ExecutionLogEntry> batch = new ArrayList<>(BATCH_SIZE);
                    for (int seq = 1; seq <= linesPerExecution; seq++) {
                        String msg = String.format(
                                "[bench][exec=%02d][seq=%04d] 订单履约对账明细批次处理通过 orderNo=ORD-%06d skuCount=12 warehouse=SH-01 traceRef=ref-%04d",
                                execNum, seq, execNum * 10000 + seq, seq);
                        batch.add(new ExecutionLogEntry(
                                execId,
                                1,
                                seq,
                                TenantScope.DEFAULT_ID,
                                LogLevel.INFO,
                                baseTimeMs + seq,
                                msg
                        ));
                        if (batch.size() >= BATCH_SIZE) {
                            store.appendBatch(batch);
                            batch.clear();
                        }
                    }
                    if (!batch.isEmpty()) {
                        store.appendBatch(batch);
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void archiveConcurrently(S3JobLogStore s3LogStore, List<String> execIds) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(WRITER_THREADS);
        try {
            List<Callable<Void>> tasks = new ArrayList<>(execIds.size());
            for (String execId : execIds) {
                tasks.add(() -> {
                    s3LogStore.archiveExecutionNow(execId);
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<ExecutionLogEntry> queryAllLogs(JobLogStore store, String execId, int expectedLines) {
        List<ExecutionLogEntry> all = new ArrayList<>(expectedLines);
        long cursor = 0L;
        while (true) {
            List<ExecutionLogEntry> page = store.query(execId, 1, cursor, 500);
            if (page.isEmpty()) {
                break;
            }
            all.addAll(page);
            cursor = page.get(page.size() - 1).seq();
            if (all.size() >= expectedLines) {
                break;
            }
        }
        return all;
    }

    private static void seedTerminalExecutionRows(HikariDataSource ds, List<String> execIds, long nowMs) throws Exception {
        String sql = """
                INSERT INTO ateng_job_execution (
                    id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                    trigger_source, status, scheduled_at, started_at, finished_at, attempt, max_retries,
                    failover_attempts, cancel_requested, execution_kind, created_at, updated_at
                ) VALUES (?, 'default', 'bench-def-logs', 'bench-logs', 'bench-logs', 'bench-logs',
                          'MANUAL', 'SUCCEEDED', ?, ?, ?, 1, 0, 0, 0, 'STANDARD', ?, ?)
                """;
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (String id : execIds) {
                ps.setString(1, id);
                ps.setLong(2, nowMs);
                ps.setLong(3, nowMs);
                ps.setLong(4, nowMs + 100L);
                ps.setLong(5, nowMs);
                ps.setLong(6, nowMs + 100L);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static long measureUploadedObjectBytes(S3LogStoreConfig config,
                                                   List<String> execIds,
                                                   long createdAtMs) throws Exception {
        long total = 0L;
        for (String execId : execIds) {
            String key = config.buildArchiveObjectKey(TenantScope.DEFAULT_ID, createdAtMs, execId, 1);
            URI uri = config.resolveUri(key, null);
            AwsSigV4Signer.SignedResult signed = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                    "HEAD",
                    uri,
                    config.region(),
                    config.accessKey(),
                    config.secretKey(),
                    config.sessionToken(),
                    Map.of(),
                    new byte[0],
                    Instant.now()
            ));
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(10));
            for (Map.Entry<String, String> h : signed.requestHeaders().entrySet()) {
                reqBuilder.header(h.getKey(), h.getValue());
            }
            HttpResponse<Void> resp = HTTP.send(reqBuilder.build(), HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("HEAD MinIO 归档对象失败: key=" + key + ", status=" + resp.statusCode());
            }
            total += resp.headers().firstValueAsLong("content-length").orElse(0L);
        }
        return total;
    }

    private static void resetLogTableAndVacuum(HikariDataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE ateng_job_execution_log");
        }
    }

    private static void analyzeLogTable(HikariDataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("ANALYZE ateng_job_execution_log");
        }
    }

    private static void vacuumFullLogTable(HikariDataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("VACUUM FULL ateng_job_execution_log");
        }
    }

    private static long queryDbLogRowCount(HikariDataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM ateng_job_execution_log")) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static double queryDbLogTableKb(HikariDataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT pg_total_relation_size('ateng_job_execution_log')")) {
            return rs.next() ? rs.getLong(1) / 1024.0 : 0.0;
        }
    }
}
