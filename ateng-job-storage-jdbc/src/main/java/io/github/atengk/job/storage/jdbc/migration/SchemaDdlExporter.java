package io.github.atengk.job.storage.jdbc.migration;

import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;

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

    public static final String GROUP_SERVER_AUTH = "server-auth";

    private SchemaDdlExporter() {
    }

    /**
     * 导出指定方言的完整幂等 DDL 文本（含 {@code V001..V003}，统一 LF 换行）。
     *
     * @param dialect 目标数据库方言
     * @return 可重复执行的 SQL 全文
     */
    public static String exportDdl(SqlDialect dialect) {
        return exportDdl(dialect, List.of());
    }

    /**
     * 导出指定方言的完整幂等 DDL 文本（核心 {@code V001..V003} 叠加可选附加迁移，统一 LF 换行）。
     *
     * @param dialect             目标数据库方言
     * @param additionalProviders 可选附加迁移列表（如 {@code SERVER_AUTH_V001}）
     * @return 可重复执行的 SQL 全文
     */
    public static String exportDdl(SqlDialect dialect, List<OptionalSchemaMigrationProvider> additionalProviders) {
        List<OptionalSchemaMigrationProvider> extras = additionalProviders == null ? List.of() : additionalProviders;
        String scopeLabel = "全量 " + JdbcSchemaMigrator.V001_VERSION + ".." + JdbcSchemaMigrator.LATEST_VERSION;
        if (!extras.isEmpty()) {
            List<String> extraVersions = extras.stream().map(OptionalSchemaMigrationProvider::version).toList();
            scopeLabel = scopeLabel + " + " + String.join(", ", extraVersions);
        }
        return exportEntries(dialect, buildCoreEntries(dialect, JdbcSchemaMigrator.migrations()),
                buildOptionalEntries(dialect, extras), scopeLabel);
    }

    /**
     * 仅导出指定方言的可选附加迁移 DDL（如独立的 {@code SERVER_AUTH_V001} 增量脚本）。
     *
     * @param dialect             目标数据库方言
     * @param additionalProviders 非空可选附加迁移列表
     * @return 可重复执行的 SQL 文本
     */
    public static String exportAdditionalDdl(SqlDialect dialect,
                                             List<OptionalSchemaMigrationProvider> additionalProviders) {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        if (additionalProviders == null || additionalProviders.isEmpty()) {
            throw new IllegalArgumentException("additionalProviders 不能为空");
        }
        List<String> versions = additionalProviders.stream().map(OptionalSchemaMigrationProvider::version).toList();
        return exportEntries(dialect, List.of(), buildOptionalEntries(dialect, additionalProviders),
                "可选扩展版本 " + String.join(", ", versions));
    }

    /**
     * 导出指定方言与单一迁移版本的幂等 DDL 文本（例如仅导出 {@code V003} / {@code V002} 增量升级脚本或 {@code V001} 基线脚本）。
     *
     * @param dialect 目标数据库方言
     * @param version 迁移版本号，如 {@code V001}、{@code V002} 或 {@code V003}
     * @return 指定版本的 SQL 文本
     */
    public static String exportVersionDdl(SqlDialect dialect, String version) {
        return exportVersionDdl(dialect, version, List.of());
    }

    /**
     * 导出指定方言与单一核心迁移版本并叠加可选附加迁移的幂等 DDL 文本。
     *
     * @param dialect             目标数据库方言
     * @param version             核心迁移版本号，如 {@code V001}、{@code V002} 或 {@code V003}
     * @param additionalProviders 可选附加迁移列表
     * @return 合并后的 SQL 文本
     */
    public static String exportVersionDdl(SqlDialect dialect,
                                          String version,
                                          List<OptionalSchemaMigrationProvider> additionalProviders) {
        JdbcSchemaMigrator.MigrationMeta meta = JdbcSchemaMigrator.findMigration(version)
                .orElseThrow(() -> new IllegalArgumentException("不支持的迁移版本: " + version));
        List<OptionalSchemaMigrationProvider> extras = additionalProviders == null ? List.of() : additionalProviders;
        String label = JdbcSchemaMigrator.V001_VERSION.equals(meta.version())
                ? "基线版本 " + meta.version()
                : "增量升级版本 " + meta.version();
        if (!extras.isEmpty()) {
            List<String> extraVersions = extras.stream().map(OptionalSchemaMigrationProvider::version).toList();
            label = label + " + " + String.join(", ", extraVersions);
        }
        return exportEntries(dialect, buildCoreEntries(dialect, List.of(meta)), buildOptionalEntries(dialect, extras), label);
    }

    /**
     * 通过标准 {@link ServiceLoader} 发现类路径中指定分组的可选附加迁移提供者。
     *
     * @param group 分组名，如 {@link #GROUP_SERVER_AUTH}
     * @return 按发现顺序去重后的提供者列表
     */
    public static List<OptionalSchemaMigrationProvider> discoverOptionalProviders(String group) {
        Map<String, OptionalSchemaMigrationProvider> discovered = new LinkedHashMap<>();
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) {
            collectProviders(ServiceLoader.load(OptionalSchemaMigrationProvider.class, tccl), group, discovered);
        }
        collectProviders(ServiceLoader.load(OptionalSchemaMigrationProvider.class,
                SchemaDdlExporter.class.getClassLoader()), group, discovered);
        return List.copyOf(discovered.values());
    }

    private static void collectProviders(ServiceLoader<OptionalSchemaMigrationProvider> loader,
                                         String group,
                                         Map<String, OptionalSchemaMigrationProvider> target) {
        for (OptionalSchemaMigrationProvider provider : loader) {
            if (group == null || group.equalsIgnoreCase(provider.group())) {
                target.putIfAbsent(provider.version(), provider);
            }
        }
    }

    private static List<ExportEntry> buildCoreEntries(SqlDialect dialect,
                                                      List<JdbcSchemaMigrator.MigrationMeta> migrations) {
        List<ExportEntry> entries = new ArrayList<>(migrations.size());
        for (JdbcSchemaMigrator.MigrationMeta meta : migrations) {
            entries.add(new ExportEntry(meta.version(), meta.description(),
                    JdbcSchemaMigrator.loadScript(dialect, meta.version())));
        }
        return entries;
    }

    private static List<ExportEntry> buildOptionalEntries(SqlDialect dialect,
                                                          List<OptionalSchemaMigrationProvider> providers) {
        List<ExportEntry> entries = new ArrayList<>(providers.size());
        for (OptionalSchemaMigrationProvider provider : providers) {
            entries.add(new ExportEntry(provider.version(), provider.description(), provider.loadScript(dialect)));
        }
        return entries;
    }

    private static String exportEntries(SqlDialect dialect,
                                        List<ExportEntry> coreEntries,
                                        List<ExportEntry> optionalEntries,
                                        String scopeLabel) {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        List<ExportEntry> all = new ArrayList<>(coreEntries.size() + optionalEntries.size());
        all.addAll(coreEntries);
        all.addAll(optionalEntries);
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

        for (int i = 0; i < all.size(); i++) {
            ExportEntry entry = all.get(i);
            String rawSql = entry.sql();
            String checksum = JdbcSchemaMigrator.sha256(rawSql);

            if (i > 0) {
                out.append('\n');
            }
            out.append("-- >>> 迁移版本: ").append(entry.version()).append(" - ").append(entry.description()).append('\n');
            out.append("-- >>> SHA-256: ").append(checksum).append("\n\n");

            if (dialect.wrapExportedDdlWithPlSqlIdempotency()) {
                for (String statement : JdbcSchemaMigrator.splitStatements(rawSql)) {
                    out.append(wrapOracleIdempotentBlock(statement)).append("\n\n");
                }
            } else {
                out.append(rawSql.replace("\r\n", "\n").stripTrailing()).append("\n\n");
            }

            out.append("-- >>> 幂等写入迁移版本账本（确保后续开启迁移器时校验和完全一致）\n");
            out.append(dialect.seedSchemaVersionSql(entry.version(), entry.description(), checksum)).append('\n');
        }
        return out.toString();
    }

    private record ExportEntry(String version, String description, String sql) {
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
        return exportToFile(dialect, outputDir, List.of());
    }

    /**
     * 导出指定方言完整 DDL（叠加可选附加迁移）至文件。
     *
     * @param dialect             目标方言
     * @param outputDir           输出目录
     * @param additionalProviders 可选附加迁移列表
     * @return 生成的文件路径
     * @throws IOException 写入失败时抛出
     */
    public static Path exportToFile(SqlDialect dialect,
                                    Path outputDir,
                                    List<OptionalSchemaMigrationProvider> additionalProviders) throws IOException {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        Objects.requireNonNull(outputDir, "outputDir 不能为空");
        Files.createDirectories(outputDir);
        List<OptionalSchemaMigrationProvider> extras = additionalProviders == null ? List.of() : additionalProviders;
        String suffix = buildOptionalFileSuffix(extras);
        Path target = outputDir.resolve(
                "ateng-job-" + dialect.name() + "-" + JdbcSchemaMigrator.LATEST_VERSION + suffix + ".sql");
        Files.writeString(target, exportDdl(dialect, extras), StandardCharsets.UTF_8);
        return target;
    }

    /**
     * 导出指定方言的单个可选附加迁移版本（如 {@code SERVER_AUTH_V001}）至文件。
     */
    public static Path exportAdditionalToFile(SqlDialect dialect,
                                              OptionalSchemaMigrationProvider provider,
                                              Path outputDir) throws IOException {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        Objects.requireNonNull(provider, "provider 不能为空");
        Objects.requireNonNull(outputDir, "outputDir 不能为空");
        Files.createDirectories(outputDir);
        Path target = outputDir.resolve("ateng-job-" + dialect.name() + "-" + provider.version() + ".sql");
        Files.writeString(target, exportAdditionalDdl(dialect, List.of(provider)), StandardCharsets.UTF_8);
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
        return exportVersionToFile(dialect, version, outputDir, List.of());
    }

    /**
     * 导出指定方言单核心版本并叠加可选附加迁移至文件。
     */
    public static Path exportVersionToFile(SqlDialect dialect,
                                           String version,
                                           Path outputDir,
                                           List<OptionalSchemaMigrationProvider> additionalProviders) throws IOException {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        Objects.requireNonNull(outputDir, "outputDir 不能为空");
        JdbcSchemaMigrator.MigrationMeta meta = JdbcSchemaMigrator.findMigration(version)
                .orElseThrow(() -> new IllegalArgumentException("不支持的迁移版本: " + version));
        Files.createDirectories(outputDir);
        List<OptionalSchemaMigrationProvider> extras = additionalProviders == null ? List.of() : additionalProviders;
        String optionalSuffix = buildOptionalFileSuffix(extras);
        String fileName = JdbcSchemaMigrator.V001_VERSION.equals(meta.version())
                ? "ateng-job-" + dialect.name() + "-" + meta.version() + optionalSuffix + ".sql"
                : "ateng-job-" + dialect.name() + "-" + meta.version() + "-incremental" + optionalSuffix + ".sql";
        Path target = outputDir.resolve(fileName);
        Files.writeString(target, exportVersionDdl(dialect, meta.version(), extras), StandardCharsets.UTF_8);
        return target;
    }

    private static String buildOptionalFileSuffix(List<OptionalSchemaMigrationProvider> extras) {
        if (extras == null || extras.isEmpty()) {
            return "";
        }
        List<String> groups = extras.stream()
                .map(OptionalSchemaMigrationProvider::group)
                .filter(g -> g != null && !g.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        return groups.isEmpty() ? "-with-extensions" : "-with-" + String.join("-", groups);
    }

    public static void main(String[] args) throws IOException {
        String dialectArg = "all";
        String versionArg = "all";
        Path outDir = Path.of("ddl");
        boolean stdout = false;
        boolean listOnly = false;
        boolean includeServerAuth = false;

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
                case "--include-server-auth" -> includeServerAuth = true;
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
        List<OptionalSchemaMigrationProvider> serverAuthProviders = List.of();
        OptionalSchemaMigrationProvider matchedOptionalVersion = null;
        if (includeServerAuth) {
            serverAuthProviders = discoverOptionalProviders(GROUP_SERVER_AUTH);
            if (serverAuthProviders.isEmpty()) {
                throw new IllegalStateException(
                        "未在类路径发现 server-auth 可选迁移扩展（请确保包含 ateng-job-server 类路径，或通过 bash scripts/export-ddl.sh --include-server-auth 执行）");
            }
        }

        if (!fullExport) {
            if (JdbcSchemaMigrator.findMigration(versionArg).isEmpty()) {
                List<OptionalSchemaMigrationProvider> allOptional = discoverOptionalProviders(null);
                for (OptionalSchemaMigrationProvider provider : allOptional) {
                    if (provider.version().equalsIgnoreCase(versionArg.trim())) {
                        matchedOptionalVersion = provider;
                        break;
                    }
                }
                if (matchedOptionalVersion == null) {
                    if (versionArg.trim().toUpperCase(Locale.ROOT).startsWith("SERVER_AUTH_")) {
                        throw new IllegalStateException(
                                "未在类路径发现 server-auth 可选迁移版本 " + versionArg
                                        + "（请确保包含 ateng-job-server 类路径，或通过 bash scripts/export-ddl.sh --include-server-auth --version "
                                        + versionArg + " 执行）");
                    }
                    throw new IllegalArgumentException("不支持的 --version 参数: " + versionArg);
                }
            }
        }

        List<SqlDialect> targetDialects = "all".equalsIgnoreCase(dialectArg)
                ? DialectDetector.availableDialects()
                : List.of(DialectDetector.forName(dialectArg));

        if (stdout) {
            for (SqlDialect dialect : targetDialects) {
                System.out.print(exportTargetDdl(dialect, fullExport, versionArg, matchedOptionalVersion, serverAuthProviders));
                if (targetDialects.size() > 1) {
                    System.out.println();
                }
            }
            return;
        }

        for (SqlDialect dialect : targetDialects) {
            Path path = exportTargetToFile(dialect, outDir, fullExport, versionArg, matchedOptionalVersion, serverAuthProviders);
            System.out.println(path.toAbsolutePath());
        }
    }

    private static String exportTargetDdl(SqlDialect dialect,
                                          boolean fullExport,
                                          String versionArg,
                                          OptionalSchemaMigrationProvider matchedOptionalVersion,
                                          List<OptionalSchemaMigrationProvider> serverAuthProviders) {
        if (matchedOptionalVersion != null) {
            return exportAdditionalDdl(dialect, List.of(matchedOptionalVersion));
        }
        return fullExport
                ? exportDdl(dialect, serverAuthProviders)
                : exportVersionDdl(dialect, versionArg, serverAuthProviders);
    }

    private static Path exportTargetToFile(SqlDialect dialect,
                                           Path outDir,
                                           boolean fullExport,
                                           String versionArg,
                                           OptionalSchemaMigrationProvider matchedOptionalVersion,
                                           List<OptionalSchemaMigrationProvider> serverAuthProviders) throws IOException {
        if (matchedOptionalVersion != null) {
            return exportAdditionalToFile(dialect, matchedOptionalVersion, outDir);
        }
        return fullExport
                ? exportToFile(dialect, outDir, serverAuthProviders)
                : exportVersionToFile(dialect, versionArg, outDir, serverAuthProviders);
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
                + String.join("|", versions) + "|SERVER_AUTH_V001>] [--include-server-auth] [--out <dir>] [--stdout] [--list]");
        System.out.println("支持方言: " + String.join(", ", names));
    }
}
