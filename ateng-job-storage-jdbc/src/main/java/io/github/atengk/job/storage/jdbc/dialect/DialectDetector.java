package io.github.atengk.job.storage.jdbc.dialect;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.spi.ConnectionProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 基于三层扩展体系解析目标数据库方言的工厂类：
 *
 * <ol>
 *   <li>显式配置指定：支持 {@code auto}、内置 8 套方言及别名、显式 {@code ansi} 通用兜底方言，
 *       以及通过 {@link SqlDialectProvider} SPI 注册的自定义方言；</li>
 *   <li>自动探测顺序：高优先级 {@link SqlDialectProvider}（{@code priority > 0}）→ 内置 8 库
 *       （{@code mariadb} 优先于 {@code mysql}，{@code kingbase} 优先于 {@code postgresql}）
 *       → 低优先级 {@link SqlDialectProvider}（{@code priority <= 0}）；</li>
 *   <li>未知库快速失败：未命中任何方言时立即抛出携带实测产品名、版本号与可操作接入指引的 {@link AtengJobException}。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class DialectDetector {

    private static final Logger log = LoggerFactory.getLogger(DialectDetector.class);

    /**
     * 触发自动探测的规范配置值。
     */
    public static final String AUTO = "auto";

    /**
     * 有限退避重试默认初始等待间隔与单次退避封顶时长。
     */
    public static final Duration DEFAULT_RETRY_INTERVAL = Duration.ofMillis(500);
    private static final long MAX_RETRY_BACKOFF_MS = 3_000L;

    private static final List<SqlDialect> ALL_DIALECTS = List.of(
            new PostgresDialect(),
            new MySqlDialect(),
            new MariaDbDialect(),
            new Dm8Dialect(),
            new KingbaseDialect(),
            new OracleDialect(),
            new H2Dialect(),
            new SqliteDialect()
    );

    private static final Comparator<SqlDialectProvider> PROVIDER_ORDER = Comparator
            .comparingInt(SqlDialectProvider::priority)
            .reversed()
            .thenComparing(p -> normalize(p.name()));

    private DialectDetector() {
    }

    /**
     * 按配置值解析目标数据库方言；为空或 {@code auto} 时自动连接数据库执行元数据探测，
     * 显式指定名称时直接按名解析而不额外获取数据库连接。
     *
     * @param configuredDialect  配置方言名（如 {@code auto} / {@code mysql} / {@code ansi} / 自定义名称）
     * @param connectionProvider 连接提供器（仅 {@code auto} 模式使用）
     * @return 解析后的方言适配器
     */
    public static SqlDialect resolve(String configuredDialect, ConnectionProvider connectionProvider) {
        return resolve(configuredDialect, connectionProvider, Duration.ZERO, DEFAULT_RETRY_INTERVAL);
    }

    /**
     * 按配置值解析目标数据库方言；当采用 {@code auto} 自动探测且 {@code retryTimeout > 0} 时，
     * 仅对数据库尚未就绪引发的连接/元数据获取瞬态异常执行有限指数退避重试，
     * 已知连接成功但目标数据库不受支持时仍立即快速失败。
     *
     * @param configuredDialect  配置方言名（如 {@code auto} / {@code mysql} / {@code ansi} / 自定义名称）
     * @param connectionProvider 连接提供器（仅 {@code auto} 模式使用）
     * @param retryTimeout       连接就绪最长等待时长（为空或 {@code <= 0} 时不重试，立即快速失败）
     * @param retryInterval      首次重试等待间隔（为空或 {@code <= 0} 时回退 500ms）
     * @return 解析后的方言适配器
     */
    public static SqlDialect resolve(String configuredDialect,
                                     ConnectionProvider connectionProvider,
                                     Duration retryTimeout,
                                     Duration retryInterval) {
        if (configuredDialect == null || configuredDialect.isBlank()
                || AUTO.equalsIgnoreCase(configuredDialect.trim())) {
            return detectWithRetry(connectionProvider, retryTimeout, retryInterval);
        }
        return forName(configuredDialect.trim());
    }

    /**
     * 通过 JDBC {@link DatabaseMetaData} 自动探测目标方言（单次探测，失败即抛异常）。
     *
     * @param connectionProvider 连接提供器
     * @return 匹配的方言适配器
     */
    public static SqlDialect detect(ConnectionProvider connectionProvider) {
        return detectWithRetry(connectionProvider, Duration.ZERO, DEFAULT_RETRY_INTERVAL);
    }

    /**
     * 通过 JDBC {@link DatabaseMetaData} 自动探测目标方言，并支持容器冷重启场景下的有限退避等待数据库就绪。
     *
     * <p>重试边界严格限定在「获取连接或读取 JDBC 元数据」阶段的瞬态连库异常（{@link SQLException} 或
     * 包装了 {@link SQLException} 的连接池初始化异常，如 HikariCP {@code PoolInitializationException}）；
     * 一旦成功连库但无法识别方言，仍立即抛出 {@link AtengJobException} 快速失败，绝不无效重试。</p>
     *
     * @param connectionProvider 连接提供器
     * @param retryTimeout       最长等待时长（为空或 {@code <= 0} 时仅探测一次）
     * @param retryInterval      首次重试退避间隔（默认 500ms，逐次翻倍并封顶 3s）
     * @return 匹配的方言适配器
     */
    public static SqlDialect detectWithRetry(ConnectionProvider connectionProvider,
                                             Duration retryTimeout,
                                             Duration retryInterval) {
        Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        long maxWaitMs = (retryTimeout == null || retryTimeout.isNegative()) ? 0L : retryTimeout.toMillis();
        long backoffMs = (retryInterval == null || retryInterval.isNegative() || retryInterval.isZero())
                ? DEFAULT_RETRY_INTERVAL.toMillis()
                : retryInterval.toMillis();

        long startNanos = System.nanoTime();
        int attempt = 0;
        while (true) {
            attempt++;
            DialectDetectionContext context;
            Connection connection = null;
            try {
                connection = connectionProvider.getConnection();
                DatabaseMetaData meta = connection.getMetaData();
                context = DialectDetectionContext.fromMetaData(meta);
            } catch (SQLException e) {
                if (!sleepBeforeRetryIfAllowed(e, attempt, startNanos, maxWaitMs, backoffMs)) {
                    throw buildDetectFailureException(attempt, startNanos, maxWaitMs, e);
                }
                backoffMs = Math.min(MAX_RETRY_BACKOFF_MS, backoffMs * 2L);
                continue;
            } catch (RuntimeException e) {
                // 连接池（如 HikariCP）冷启动数据库未就绪时可能抛出包装 SQLException 的 RuntimeException
                if (!isTransientConnectionFailure(e)) {
                    throw e;
                }
                if (!sleepBeforeRetryIfAllowed(e, attempt, startNanos, maxWaitMs, backoffMs)) {
                    throw buildDetectFailureException(attempt, startNanos, maxWaitMs, e);
                }
                backoffMs = Math.min(MAX_RETRY_BACKOFF_MS, backoffMs * 2L);
                continue;
            } finally {
                if (connection != null) {
                    connectionProvider.releaseConnection(connection);
                }
            }
            // 连库并获取元数据已成功：方言匹配失败必须立即快速失败，不进入连库重试循环
            return detect(context);
        }
    }

    private static boolean sleepBeforeRetryIfAllowed(Throwable cause,
                                                     int attempt,
                                                     long startNanos,
                                                     long maxWaitMs,
                                                     long nextBackoffMs) {
        if (maxWaitMs <= 0L) {
            return false;
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        long remainingMs = maxWaitMs - elapsedMs;
        if (remainingMs <= 0L) {
            return false;
        }
        long sleepMs = Math.min(remainingMs, Math.max(1L, nextBackoffMs));
        log.warn("数据库尚未就绪，探测数据库方言第 {} 次失败，将在 {} ms 后重试（已等待 {} ms / 上限 {} ms）: {}",
                attempt, sleepMs, elapsedMs, maxWaitMs, cause.getMessage());
        try {
            Thread.sleep(sleepMs);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AtengJobException("等待数据库就绪以探测方言时线程被中断", ie);
        }
    }

    private static AtengJobException buildDetectFailureException(int attempt,
                                                                 long startNanos,
                                                                 long maxWaitMs,
                                                                 Throwable cause) {
        if (maxWaitMs > 0L && attempt > 1) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            return new AtengJobException(
                    "探测数据库方言失败（共重试 " + attempt + " 次、等待 " + elapsedMs + " ms 后数据库仍不可达）",
                    cause);
        }
        return new AtengJobException("探测数据库方言失败", cause);
    }

    private static boolean isTransientConnectionFailure(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth < 16) {
            if (cursor instanceof SQLException) {
                return true;
            }
            String className = cursor.getClass().getName();
            if (className.contains("PoolInitializationException")
                    || className.contains("CannotGetJdbcConnectionException")) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 按 JDBC 产品名称匹配数据库方言（自动融合外部 {@link SqlDialectProvider} 与内置 8 库）。
     *
     * @param productName 数据库产品名
     * @return 匹配的方言适配器
     */
    public static SqlDialect detectByProductName(String productName) {
        return detect(DialectDetectionContext.ofProductName(productName));
    }

    /**
     * 按完整探测上下文匹配数据库方言（自动通过 {@link ServiceLoader} 发现外部 {@link SqlDialectProvider}）。
     *
     * @param context JDBC 探测上下文
     * @return 匹配的方言适配器
     */
    public static SqlDialect detect(DialectDetectionContext context) {
        return detect(context, discoverProviders());
    }

    /**
     * 使用给定 {@link SqlDialectProvider} 列表按优先级顺序执行探测（便于隔离测试与自定义装配）。
     *
     * @param context   JDBC 探测上下文
     * @param providers 外部方言提供者列表
     * @return 匹配的方言适配器
     */
    public static SqlDialect detect(DialectDetectionContext context, List<SqlDialectProvider> providers) {
        Objects.requireNonNull(context, "context 不能为空");
        SqlDialect resolved = resolveWithPriority(
                providers,
                provider -> provider.supports(context),
                () -> matchBuiltinByProductName(context.databaseProductName()));
        if (resolved != null) {
            return resolved;
        }

        // 未知数据库默认快速失败并输出可操作指引
        String productDesc = context.databaseProductName().isEmpty()
                ? "<unknown>"
                : context.databaseProductName();
        if (!context.databaseProductVersion().isEmpty()) {
            productDesc = productDesc + " (" + context.databaseProductVersion() + ")";
        }
        throw new AtengJobException(
                "暂不支持自动识别的数据库方言: " + productDesc
                        + "。可通过以下任一方式接入："
                        + "1) 协议兼容库请显式指定兼容方言，例如 ateng.job.storage.dialect=mysql|postgresql|oracle"
                        + "（独立服务端环境变量 ATENG_JOB_STORAGE_DIALECT）；"
                        + "2) 标准 SQL 关系库可显式设置 ateng.job.storage.dialect=ansi 并配合 SchemaDdlExporter 导出 DDL；"
                        + "3) 异构库可继承 AbstractAnsiSqlDialect 注册 Spring @Bean SqlDialect 或实现 SqlDialectProvider SPI 扩展。");
    }

    /**
     * 按方言规范名或常见别名解析方言实例（覆盖内置 8 库、{@code ansi} 与外部 {@link SqlDialectProvider}）。
     *
     * @param dialectName 方言名称或别名
     * @return 对应的方言适配器
     */
    public static SqlDialect forName(String dialectName) {
        return forName(dialectName, discoverProviders());
    }

    /**
     * 使用给定外部 {@link SqlDialectProvider} 列表按名称或别名解析方言实例。
     *
     * @param dialectName 方言名称或别名
     * @param providers   外部方言提供者列表
     * @return 对应的方言适配器
     */
    public static SqlDialect forName(String dialectName, List<SqlDialectProvider> providers) {
        if (dialectName == null || dialectName.isBlank()) {
            throw new IllegalArgumentException("方言名称不能为空");
        }
        String normalized = normalize(dialectName);
        List<SqlDialectProvider> sorted = sortProviders(providers);
        SqlDialect resolved = resolveWithPriority(
                sorted,
                provider -> matchesName(provider, normalized),
                () -> matchBuiltinByName(normalized));
        if (resolved != null) {
            return resolved;
        }

        List<String> validNames = new ArrayList<>();
        for (SqlDialect dialect : ALL_DIALECTS) {
            validNames.add(dialect.name());
        }
        validNames.add(AnsiSqlDialect.NAME);
        for (SqlDialectProvider provider : sorted) {
            String pName = normalize(provider.name());
            if (!pName.isEmpty() && !validNames.contains(pName)) {
                validNames.add(pName);
            }
        }
        throw new IllegalArgumentException("未知的数据库方言名称: " + dialectName
                + "（可选值: " + String.join(", ", validNames) + "）");
    }

    private static SqlDialect resolveWithPriority(List<SqlDialectProvider> providers,
                                                  Predicate<SqlDialectProvider> matcher,
                                                  Supplier<SqlDialect> builtinSupplier) {
        List<SqlDialectProvider> sorted = sortProviders(providers);
        for (SqlDialectProvider provider : sorted) {
            if (provider.priority() > SqlDialectProvider.BUILTIN_PRIORITY && matcher.test(provider)) {
                return requireDialect(provider);
            }
        }
        SqlDialect builtin = builtinSupplier.get();
        if (builtin != null) {
            return builtin;
        }
        for (SqlDialectProvider provider : sorted) {
            if (provider.priority() <= SqlDialectProvider.BUILTIN_PRIORITY && matcher.test(provider)) {
                return requireDialect(provider);
            }
        }
        return null;
    }

    /**
     * 返回全部 8 套内置目标数据库方言的固定顺序不可变列表。
     *
     * @return 内置 8 库方言列表
     */
    public static List<SqlDialect> allDialects() {
        return ALL_DIALECTS;
    }

    /**
     * 返回当前运行环境中全部可用方言（内置 8 库 + 显式 {@code ansi} + 已发现外部 {@link SqlDialectProvider}）。
     *
     * @return 去重后的可用方言列表
     */
    public static List<SqlDialect> availableDialects() {
        List<SqlDialectProvider> sorted = sortProviders(discoverProviders());
        Map<String, SqlDialect> merged = new LinkedHashMap<>();
        for (SqlDialect dialect : ALL_DIALECTS) {
            merged.put(normalize(dialect.name()), dialect);
        }
        merged.put(AnsiSqlDialect.NAME, new AnsiSqlDialect());
        for (SqlDialectProvider provider : sorted) {
            SqlDialect dialect = requireDialect(provider);
            String key = normalize(dialect.name());
            if (provider.priority() > SqlDialectProvider.BUILTIN_PRIORITY || !merged.containsKey(key)) {
                merged.put(key, dialect);
            }
        }
        return List.copyOf(merged.values());
    }

    /**
     * 通过 {@link ServiceLoader} 发现全部外部 {@link SqlDialectProvider}（同时兼容上下文与类加载器）。
     *
     * @return 按优先级降序排列的提供者列表
     */
    public static List<SqlDialectProvider> discoverProviders() {
        Set<ClassLoader> loaders = new LinkedHashSet<>();
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) {
            loaders.add(tccl);
        }
        ClassLoader own = DialectDetector.class.getClassLoader();
        if (own != null) {
            loaders.add(own);
        }

        Map<String, SqlDialectProvider> discovered = new LinkedHashMap<>();
        for (ClassLoader loader : loaders) {
            for (SqlDialectProvider provider : ServiceLoader.load(SqlDialectProvider.class, loader)) {
                if (provider != null && provider.name() != null && !provider.name().isBlank()) {
                    discovered.putIfAbsent(provider.getClass().getName(), provider);
                }
            }
        }
        return sortProviders(new ArrayList<>(discovered.values()));
    }

    private static SqlDialect matchBuiltinByProductName(String productName) {
        String normalized = normalize(productName);
        if (normalized.contains("mariadb")) {
            return new MariaDbDialect();
        }
        if (normalized.contains("kingbase")) {
            return new KingbaseDialect();
        }
        if (normalized.contains("postgresql") || normalized.contains("postgres")) {
            return new PostgresDialect();
        }
        if (normalized.contains("mysql")) {
            return new MySqlDialect();
        }
        if (normalized.contains("dm dbms") || normalized.contains("dameng") || normalized.equals("dm")
                || normalized.startsWith("dm ") || normalized.contains("dm8")) {
            return new Dm8Dialect();
        }
        if (normalized.contains("oracle")) {
            return new OracleDialect();
        }
        if (normalized.contains("sqlite")) {
            return new SqliteDialect();
        }
        if (normalized.contains("h2")) {
            return new H2Dialect();
        }
        return null;
    }

    private static SqlDialect matchBuiltinByName(String normalized) {
        return switch (normalized) {
            case "postgresql", "postgres", "pg" -> new PostgresDialect();
            case "mysql", "mysql8" -> new MySqlDialect();
            case "mariadb" -> new MariaDbDialect();
            case "dm8", "dm", "dameng" -> new Dm8Dialect();
            case "kingbase", "kingbasees" -> new KingbaseDialect();
            case "oracle" -> new OracleDialect();
            case "h2" -> new H2Dialect();
            case "sqlite", "sqlite3" -> new SqliteDialect();
            case AnsiSqlDialect.NAME, "ansi-sql" -> new AnsiSqlDialect();
            default -> null;
        };
    }

    private static List<SqlDialectProvider> sortProviders(List<SqlDialectProvider> providers) {
        if (providers == null || providers.isEmpty()) {
            return List.of();
        }
        List<SqlDialectProvider> valid = new ArrayList<>(providers.size());
        for (SqlDialectProvider provider : providers) {
            if (provider != null && provider.name() != null && !provider.name().isBlank()) {
                valid.add(provider);
            }
        }
        valid.sort(PROVIDER_ORDER);
        return valid;
    }

    private static boolean matchesName(SqlDialectProvider provider, String normalizedTarget) {
        if (normalizedTarget.equals(normalize(provider.name()))) {
            return true;
        }
        Set<String> aliases = provider.aliases();
        if (aliases != null) {
            for (String alias : aliases) {
                if (normalizedTarget.equals(normalize(alias))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static SqlDialect requireDialect(SqlDialectProvider provider) {
        return Objects.requireNonNull(provider.create(),
                "SqlDialectProvider.create() 不能返回 null: " + provider.getClass().getName());
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
