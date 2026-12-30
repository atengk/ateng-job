package io.github.atengk.job.benchmark;

import java.nio.file.Path;
import java.util.Locale;

/**
 * 性能基准套件 CLI 命令行参数解析器。
 *
 * <p>支持选择单个或全部压测套件、切换快速验证/标准压测档位、开启虚拟线程以及覆写外部基础设施连接参数，
 * 默认凭据均为本地基准编排占位默认值（可通过对应 {@code BENCH_*} 环境变量覆盖）。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public record BenchmarkCliOptions(
        Suite suite,
        boolean quickMode,
        boolean virtualThreads,
        Path outputPath,
        String pgUrl,
        String pgUser,
        String pgPassword,
        String mysqlUrl,
        String mysqlUser,
        String mysqlPassword,
        String redisUri,
        String lokiEndpoint,
        String minioEndpoint,
        String minioAccessKey,
        String minioSecretKey,
        String minioBucket,
        Path serverJarPath,
        int serverPort
) {

    /**
     * 可选压测套件枚举。
     */
    public enum Suite {
        ALL,
        RDBMS,
        REDIS,
        HTTP_PULL,
        LOGS;

        static Suite parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("--suite 不能为空，可选值: all | rdbms | redis | http-pull | logs");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "all" -> ALL;
                case "rdbms" -> RDBMS;
                case "redis" -> REDIS;
                case "http-pull", "http_pull", "httppull" -> HTTP_PULL;
                case "logs", "log" -> LOGS;
                default -> throw new IllegalArgumentException(
                        "不支持的压测套件 [" + raw + "]，可选值: all | rdbms | redis | http-pull | logs");
            };
        }
    }

    /**
     * 解析命令行参数并融合 {@code BENCH_*} 环境变量默认值。
     *
     * @param args 命令行参数数组
     * @return 不可变配置对象
     */
    public static BenchmarkCliOptions parse(String[] args) {
        Suite suite = Suite.ALL;
        boolean quickMode = false;
        boolean virtualThreads = Boolean.parseBoolean(envOrDefault("BENCH_VIRTUAL_THREADS", "false"));
        Path outputPath = Path.of("RESULTS.md");

        String pgPort = envOrDefault("BENCH_PG_PORT", "25432");
        String pgDb = envOrDefault("BENCH_PG_DB", "ateng_job_bench");
        String pgUrl = envOrDefault("BENCH_PG_URL", "jdbc:postgresql://127.0.0.1:" + pgPort + "/" + pgDb);
        String pgUser = envOrDefault("BENCH_PG_USER", "ateng_bench");
        String pgPassword = envOrDefault("BENCH_PG_PASSWORD", "YOUR_BENCH_PG_PASSWORD");

        String mysqlPort = envOrDefault("BENCH_MYSQL_PORT", "23306");
        String mysqlDb = envOrDefault("BENCH_MYSQL_DB", "ateng_job_bench");
        String mysqlUrl = envOrDefault(
                "BENCH_MYSQL_URL",
                "jdbc:mysql://127.0.0.1:" + mysqlPort + "/" + mysqlDb
                        + "?useSSL=false&allowPublicKeyRetrieval=true&rewriteBatchedStatements=true&serverTimezone=UTC");
        String mysqlUser = envOrDefault("BENCH_MYSQL_USER", "ateng_bench");
        String mysqlPassword = envOrDefault("BENCH_MYSQL_PASSWORD", "YOUR_BENCH_MYSQL_PASSWORD");

        String redisPort = envOrDefault("BENCH_REDIS_PORT", "26379");
        String redisUri = envOrDefault("BENCH_REDIS_URI", "redis://127.0.0.1:" + redisPort + "/0");

        String lokiPort = envOrDefault("BENCH_LOKI_PORT", "23100");
        String lokiEndpoint = envOrDefault("BENCH_LOKI_ENDPOINT", "http://127.0.0.1:" + lokiPort);

        String minioPort = envOrDefault("BENCH_MINIO_PORT", "29000");
        String minioEndpoint = envOrDefault("BENCH_MINIO_ENDPOINT", "http://127.0.0.1:" + minioPort);
        String minioAccessKey = envOrDefault("BENCH_MINIO_USER", "YOUR_BENCH_MINIO_USER");
        String minioSecretKey = envOrDefault("BENCH_MINIO_PASSWORD", "YOUR_BENCH_MINIO_PASSWORD");
        String minioBucket = envOrDefault("BENCH_MINIO_BUCKET", "ateng-job-bench-logs");

        // 留空时由 HttpPullScalingBenchmark 按目录通配自动发现当前版本 ateng-job-server-*.jar，消除版本号硬编码漂移
        Path serverJarPath = envOrNull("BENCH_SERVER_JAR") != null
                ? Path.of(envOrNull("BENCH_SERVER_JAR"))
                : null;
        int serverPort = Integer.parseInt(envOrDefault("BENCH_SERVER_PORT", "28080"));

        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--suite" -> suite = Suite.parse(requireNextValue(args, ++i, "--suite"));
                    case "--quick" -> quickMode = true;
                    case "--virtual-threads" -> virtualThreads = true;
                    case "--output" -> outputPath = Path.of(requireNextValue(args, ++i, "--output"));
                    case "--pg-url" -> pgUrl = requireNextValue(args, ++i, "--pg-url");
                    case "--pg-user" -> pgUser = requireNextValue(args, ++i, "--pg-user");
                    case "--pg-password" -> pgPassword = requireNextValue(args, ++i, "--pg-password");
                    case "--mysql-url" -> mysqlUrl = requireNextValue(args, ++i, "--mysql-url");
                    case "--mysql-user" -> mysqlUser = requireNextValue(args, ++i, "--mysql-user");
                    case "--mysql-password" -> mysqlPassword = requireNextValue(args, ++i, "--mysql-password");
                    case "--redis-uri" -> redisUri = requireNextValue(args, ++i, "--redis-uri");
                    case "--loki-endpoint" -> lokiEndpoint = requireNextValue(args, ++i, "--loki-endpoint");
                    case "--minio-endpoint" -> minioEndpoint = requireNextValue(args, ++i, "--minio-endpoint");
                    case "--minio-access-key" -> minioAccessKey = requireNextValue(args, ++i, "--minio-access-key");
                    case "--minio-secret-key" -> minioSecretKey = requireNextValue(args, ++i, "--minio-secret-key");
                    case "--minio-bucket" -> minioBucket = requireNextValue(args, ++i, "--minio-bucket");
                    case "--server-jar" -> serverJarPath = Path.of(requireNextValue(args, ++i, "--server-jar"));
                    case "--server-port" -> serverPort = Integer.parseInt(requireNextValue(args, ++i, "--server-port"));
                    default -> throw new IllegalArgumentException("未知命令行参数: " + arg);
                }
            }
        }

        return new BenchmarkCliOptions(
                suite,
                quickMode,
                virtualThreads,
                outputPath,
                pgUrl,
                pgUser,
                pgPassword,
                mysqlUrl,
                mysqlUser,
                mysqlPassword,
                redisUri,
                lokiEndpoint,
                minioEndpoint,
                minioAccessKey,
                minioSecretKey,
                minioBucket,
                serverJarPath,
                serverPort
        );
    }

    private static String requireNextValue(String[] args, int index, String flag) {
        if (index >= args.length || args[index] == null || args[index].isBlank()) {
            throw new IllegalArgumentException("参数 " + flag + " 缺少有效取值");
        }
        return args[index];
    }

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String envOrNull(String key) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
