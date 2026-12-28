package io.github.atengk.job.storage.jdbc.migration;

import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 全方言幂等 DDL 导出器与命令行工具，供关闭 {@code ateng.job.schema.auto-migrate=false} 后交付 DBA 审核执行。
 *
 * <p>导出的每份 SQL 文件包含完整 6 张 {@code ateng_job_*} 核心表、索引（Oracle 自动包装为 PL/SQL 幂等异常块）
 * 及与 {@link JdbcSchemaMigrator} 运行期校验完全一致的 SHA-256 版本账本幂等入账语句。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class SchemaDdlExporter {

    private SchemaDdlExporter() {
    }

    /**
     * 导出指定方言的完整幂等 DDL 文本（统一 LF 换行）。
     *
     * @param dialect 目标数据库方言
     * @return 可重复执行的 SQL 全文
     */
    public static String exportDdl(SqlDialect dialect) {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        StringBuilder out = new StringBuilder(4096);
        out.append("-- ============================================================================\n");
        out.append("-- ateng-job M1 数据库表结构 DDL 导出（方言: ").append(dialect.name()).append("）\n");
        out.append("-- 说明: 本文件由 SchemaDdlExporter 自动生成，支持重复幂等执行，可直接交付 DBA 审批。\n");
        out.append("--       启用手动变更流程时请同步配置 ateng.job.schema.auto-migrate=false。\n");
        out.append("-- ============================================================================\n\n");

        for (JdbcSchemaMigrator.MigrationMeta meta : JdbcSchemaMigrator.migrations()) {
            String rawSql = JdbcSchemaMigrator.loadScript(dialect, meta.version());
            String checksum = JdbcSchemaMigrator.sha256(rawSql);

            out.append("-- >>> 迁移版本: ").append(meta.version()).append(" - ").append(meta.description()).append('\n');
            out.append("-- >>> SHA-256: ").append(checksum).append("\n\n");

            if (dialect.wrapExportedDdlWithPlSqlIdempotency()) {
                for (String statement : JdbcSchemaMigrator.splitStatements(rawSql)) {
                    out.append(wrapOracleIdempotentBlock(statement)).append("\n\n");
                }
            } else {
                out.append(rawSql.replace("\r\n", "\n").stripTrailing()).append("\n\n");
            }

            out.append("-- >>> 幂等写入迁移版本账本（确保后续开启迁移器时校验和完全一致）\n");
            out.append(dialect.seedSchemaVersionSql(meta.version(), meta.description(), checksum)).append('\n');
        }
        return out.toString();
    }

    /**
     * 批量导出全部 8 套内置目标数据库方言 DDL 至指定目录（UTF-8 无 BOM + LF）。
     *
     * @param outputDir 输出目录
     * @return 实际生成的 SQL 文件路径列表
     * @throws IOException 写入失败时抛出
     */
    public static List<Path> exportAll(Path outputDir) throws IOException {
        return exportDialects(DialectDetector.allDialects(), outputDir);
    }

    /**
     * 批量导出当前环境全部可用方言（内置 8 库 + {@code ansi} + 外部 {@code SqlDialectProvider}）DDL。
     *
     * @param outputDir 输出目录
     * @return 实际生成的 SQL 文件路径列表
     * @throws IOException 写入失败时抛出
     */
    public static List<Path> exportAllAvailable(Path outputDir) throws IOException {
        return exportDialects(DialectDetector.availableDialects(), outputDir);
    }

    private static List<Path> exportDialects(List<SqlDialect> dialects, Path outputDir) throws IOException {
        Objects.requireNonNull(outputDir, "outputDir 不能为空");
        Files.createDirectories(outputDir);
        List<Path> written = new ArrayList<>(dialects.size());
        for (SqlDialect dialect : dialects) {
            written.add(exportToFile(dialect, outputDir));
        }
        return written;
    }

    /**
     * 导出指定方言 DDL 到 {@code <outputDir>/ateng-job-<dialect>-V001.sql}。
     *
     * @param dialect   目标方言
     * @param outputDir 输出目录
     * @return 生成的文件路径
     * @throws IOException 写入失败时抛出
     */
    public static Path exportToFile(SqlDialect dialect, Path outputDir) throws IOException {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        Objects.requireNonNull(outputDir, "outputDir 不能为空");
        Files.createDirectories(outputDir);
        Path target = outputDir.resolve("ateng-job-" + dialect.name() + "-" + JdbcSchemaMigrator.V001_VERSION + ".sql");
        Files.writeString(target, exportDdl(dialect), StandardCharsets.UTF_8);
        return target;
    }

    public static void main(String[] args) throws IOException {
        String dialectArg = "all";
        Path outDir = Path.of("ddl");
        boolean stdout = false;
        boolean listOnly = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--dialect" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("--dialect 缺少参数值");
                    }
                    dialectArg = args[++i];
                }
                case "--out" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("--out 缺少目录路径");
                    }
                    outDir = Path.of(args[++i]);
                }
                case "--stdout" -> stdout = true;
                case "--list" -> listOnly = true;
                case "-h", "--help" -> {
                    printUsage();
                    return;
                }
                default -> throw new IllegalArgumentException("未知参数: " + arg);
            }
        }

        if (listOnly) {
            for (SqlDialect dialect : DialectDetector.availableDialects()) {
                System.out.println(dialect.name());
            }
            return;
        }

        if (stdout) {
            if ("all".equalsIgnoreCase(dialectArg)) {
                for (SqlDialect dialect : DialectDetector.availableDialects()) {
                    System.out.print(exportDdl(dialect));
                    System.out.println();
                }
            } else {
                System.out.print(exportDdl(DialectDetector.forName(dialectArg)));
            }
            return;
        }

        if ("all".equalsIgnoreCase(dialectArg)) {
            for (Path path : exportAllAvailable(outDir)) {
                System.out.println(path.toAbsolutePath());
            }
        } else {
            Path path = exportToFile(DialectDetector.forName(dialectArg), outDir);
            System.out.println(path.toAbsolutePath());
        }
    }

    private static String wrapOracleIdempotentBlock(String statement) {
        String escaped = statement.replace("'", "''");
        return "BEGIN\n"
                + "    EXECUTE IMMEDIATE '" + escaped + "';\n"
                + "EXCEPTION\n"
                + "    WHEN OTHERS THEN\n"
                + "        IF SQLCODE NOT IN (-955, -1408) THEN\n"
                + "            RAISE;\n"
                + "        END IF;\n"
                + "END;\n"
                + "/";
    }

    private static void printUsage() {
        List<String> names = DialectDetector.availableDialects().stream().map(SqlDialect::name).toList();
        System.out.println("用法: SchemaDdlExporter [--dialect <name|all>] [--out <dir>] [--stdout] [--list]");
        System.out.println("支持方言: " + String.join(", ", names));
    }
}
