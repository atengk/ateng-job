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
 * <p>支持两种导出形态：全量脚本（{@code V001..V003}，面向全新库初始化，覆盖 12 张 {@code ateng_job_*} 核心表与索引）
 * 与单版本/增量脚本（如 {@code --version V002} / {@code --version V003}，面向存量库零破坏升级）。Oracle 自动包装为 PL/SQL 幂等异常块，
 * 且每个版本均附带与 {@link JdbcSchemaMigrator} 运行期校验完全一致的 SHA-256 版本账本幂等入账语句。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class SchemaDdlExporter {

    private SchemaDdlExporter() {
    }

    /**
     * 导出指定方言的完整幂等 DDL 文本（含 {@code V001..V003}，统一 LF 换行）。
     *
     * @param dialect 目标数据库方言
     * @return 可重复执行的 SQL 全文
     */
    public static String exportDdl(SqlDialect dialect) {
        return exportMigrations(dialect, JdbcSchemaMigrator.migrations(),
                "全量 " + JdbcSchemaMigrator.V001_VERSION + ".." + JdbcSchemaMigrator.LATEST_VERSION);
    }

    /**
     * 导出指定方言与单一迁移版本的幂等 DDL 文本（例如仅导出 {@code V003} / {@code V002} 增量升级脚本或 {@code V001} 基线脚本）。
     *
     * @param dialect 目标数据库方言
     * @param version 迁移版本号，如 {@code V001}、{@code V002} 或 {@code V003}
     * @return 指定版本的 SQL 文本
     */
    public static String exportVersionDdl(SqlDialect dialect, String version) {
        JdbcSchemaMigrator.MigrationMeta meta = JdbcSchemaMigrator.findMigration(version)
                .orElseThrow(() -> new IllegalArgumentException("不支持的迁移版本: " + version));
        String label = JdbcSchemaMigrator.V001_VERSION.equals(meta.version())
                ? "基线版本 " + meta.version()
                : "增量升级版本 " + meta.version();
        return exportMigrations(dialect, List.of(meta), label);
    }

    private static String exportMigrations(SqlDialect dialect,
                                           List<JdbcSchemaMigrator.MigrationMeta> migrations,
                                           String scopeLabel) {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        StringBuilder out = new StringBuilder(4096);
        out.append("-- ============================================================================\n");
        out.append("-- ateng-job 数据库表结构 DDL 导出（").append(scopeLabel)
                .append("，方言: ").append(dialect.name()).append("）\n");
        out.append("-- 说明: 本文件由 SchemaDdlExporter 自动生成，可直接交付 DBA 审批执行。\n");
        if ("dm8".equals(dialect.name()) || "sqlite".equals(dialect.name()) || "ansi".equals(dialect.name())) {
            out.append("--       注：当前方言原生不支持 ADD COLUMN IF NOT EXISTS，DBA 重复执行增量脚本时需跳过重复列错误码（自动迁移器已内置跳过）。\n");
        } else {
            out.append("--       本方言脚本支持重复幂等执行，可直接交付 DBA 审批或重入。\n");
        }
        out.append("--       启用手动变更流程时请同步配置 ateng.job.schema.auto-migrate=false。\n");
        out.append("-- ============================================================================\n\n");

        for (int i = 0; i < migrations.size(); i++) {
            JdbcSchemaMigrator.MigrationMeta meta = migrations.get(i);
            String rawSql = JdbcSchemaMigrator.loadScript(dialect, meta.version());
            String checksum = JdbcSchemaMigrator.sha256(rawSql);

            if (i > 0) {
                out.append('\n');
            }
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
     * 批量导出全部 8 套内置目标数据库方言的完整 DDL 至指定目录（UTF-8 无 BOM + LF）。
     *
     * @param outputDir 输出目录
     * @return 实际生成的 SQL 文件路径列表
     * @throws IOException 写入失败时抛出
     */
    public static List<Path> exportAll(Path outputDir) throws IOException {
        return exportDialects(DialectDetector.allDialects(), outputDir, null);
    }

    /**
     * 批量导出当前环境全部可用方言（内置 8 库 + {@code ansi} + 外部 {@code SqlDialectProvider}）完整 DDL。
     *
     * @param outputDir 输出目录
     * @return 实际生成的 SQL 文件路径列表
     * @throws IOException 写入失败时抛出
     */
    public static List<Path> exportAllAvailable(Path outputDir) throws IOException {
        return exportDialects(DialectDetector.availableDialects(), outputDir, null);
    }

    /**
     * 批量导出当前环境全部可用方言的指定版本（含增量）DDL。
     *
     * @param version   目标版本，如 {@code V001}、{@code V002} 或 {@code V003}
     * @param outputDir 输出目录
     * @return 实际生成的 SQL 文件路径列表
     * @throws IOException 写入失败时抛出
     */
    public static List<Path> exportAllAvailableVersion(String version, Path outputDir) throws IOException {
        return exportDialects(DialectDetector.availableDialects(), outputDir, version);
    }

    private static List<Path> exportDialects(List<SqlDialect> dialects, Path outputDir, String version)
            throws IOException {
        Objects.requireNonNull(outputDir, "outputDir 不能为空");
        Files.createDirectories(outputDir);
        List<Path> written = new ArrayList<>(dialects.size());
        for (SqlDialect dialect : dialects) {
            if (version == null) {
                written.add(exportToFile(dialect, outputDir));
            } else {
                written.add(exportVersionToFile(dialect, version, outputDir));
            }
        }
        return written;
    }

    /**
     * 导出指定方言完整 DDL（{@code V001..V003}）到 {@code <outputDir>/ateng-job-<dialect>-V003.sql}。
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
        Path target = outputDir.resolve("ateng-job-" + dialect.name() + "-" + JdbcSchemaMigrator.LATEST_VERSION + ".sql");
        Files.writeString(target, exportDdl(dialect), StandardCharsets.UTF_8);
        return target;
    }

    /**
     * 导出指定方言单版本 DDL 至文件：{@code V001} 写出 {@code ateng-job-<dialect>-V001.sql}，
     * 增量版本（如 {@code V002} / {@code V003}）写出 {@code ateng-job-<dialect>-<version>-incremental.sql}。
     *
     * @param dialect   目标方言
     * @param version   版本号，如 {@code V001}、{@code V002} 或 {@code V003}
     * @param outputDir 输出目录
     * @return 生成的文件路径
     * @throws IOException 写入失败时抛出
     */
    public static Path exportVersionToFile(SqlDialect dialect, String version, Path outputDir) throws IOException {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        Objects.requireNonNull(outputDir, "outputDir 不能为空");
        JdbcSchemaMigrator.MigrationMeta meta = JdbcSchemaMigrator.findMigration(version)
                .orElseThrow(() -> new IllegalArgumentException("不支持的迁移版本: " + version));
        Files.createDirectories(outputDir);
        String fileName = JdbcSchemaMigrator.V001_VERSION.equals(meta.version())
                ? "ateng-job-" + dialect.name() + "-" + meta.version() + ".sql"
                : "ateng-job-" + dialect.name() + "-" + meta.version() + "-incremental.sql";
        Path target = outputDir.resolve(fileName);
        Files.writeString(target, exportVersionDdl(dialect, meta.version()), StandardCharsets.UTF_8);
        return target;
    }

    public static void main(String[] args) throws IOException {
        String dialectArg = "all";
        String versionArg = "all";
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
                case "--version" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("--version 缺少参数值");
                    }
                    versionArg = args[++i];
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

        boolean fullExport = "all".equalsIgnoreCase(versionArg);
        final String requestedVersion = versionArg;
        if (!fullExport) {
            JdbcSchemaMigrator.findMigration(requestedVersion)
                    .orElseThrow(() -> new IllegalArgumentException("不支持的 --version 参数: " + requestedVersion));
        }

        if (stdout) {
            if ("all".equalsIgnoreCase(dialectArg)) {
                for (SqlDialect dialect : DialectDetector.availableDialects()) {
                    System.out.print(fullExport ? exportDdl(dialect) : exportVersionDdl(dialect, versionArg));
                    System.out.println();
                }
            } else {
                SqlDialect dialect = DialectDetector.forName(dialectArg);
                System.out.print(fullExport ? exportDdl(dialect) : exportVersionDdl(dialect, versionArg));
            }
            return;
        }

        if ("all".equalsIgnoreCase(dialectArg)) {
            List<Path> paths = fullExport
                    ? exportAllAvailable(outDir)
                    : exportAllAvailableVersion(versionArg, outDir);
            for (Path path : paths) {
                System.out.println(path.toAbsolutePath());
            }
        } else {
            SqlDialect dialect = DialectDetector.forName(dialectArg);
            Path path = fullExport
                    ? exportToFile(dialect, outDir)
                    : exportVersionToFile(dialect, versionArg, outDir);
            System.out.println(path.toAbsolutePath());
        }
    }

    private static String wrapOracleIdempotentBlock(String statement) {
        String escaped = statement.replace("'", "''");
        return "BEGIN\n"
                + "    EXECUTE IMMEDIATE '" + escaped + "';\n"
                + "EXCEPTION\n"
                + "    WHEN OTHERS THEN\n"
                + "        IF SQLCODE NOT IN (-955, -1408, -1430) THEN\n"
                + "            RAISE;\n"
                + "        END IF;\n"
                + "END;\n"
                + "/";
    }

    private static void printUsage() {
        List<String> names = DialectDetector.availableDialects().stream().map(SqlDialect::name).toList();
        List<String> versions = JdbcSchemaMigrator.migrations().stream()
                .map(JdbcSchemaMigrator.MigrationMeta::version)
                .toList();
        System.out.println("用法: SchemaDdlExporter [--dialect <name|all>] [--version <all|"
                + String.join("|", versions) + ">] [--out <dir>] [--stdout] [--list]");
        System.out.println("支持方言: " + String.join(", ", names));
    }
}
