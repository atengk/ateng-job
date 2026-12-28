package io.github.atengk.job.storage.jdbc.dialect;

import java.util.Set;

/**
 * 可插拔数据库方言扩展 SPI，通过 Java 标准 {@link java.util.ServiceLoader} 自动发现。
 *
 * <p>外部开发者可将实现打包为独立 JAR（在 {@code META-INF/services/io.github.atengk.job.storage.jdbc.dialect.SqlDialectProvider}
 * 注册实现类全限定名），放入宿主类路径或 {@code ateng-job-server} 的外置 {@code ./drivers} 目录，
 * 即可在自动探测、{@code ateng.job.storage.dialect=<name>} 按名指定、迁移器与 {@code SchemaDdlExporter} 中全链路生效。</p>
 *
 * <p>优先级约定：数值越大优先级越高。{@link #priority()} 大于 {@link #BUILTIN_PRIORITY}（{@code 0}）的提供者
 * 优先于内置 8 套方言执行探测（用于细粒度覆写特定版本或定制分支）；小于等于 {@code 0} 的提供者（默认 {@link #DEFAULT_PRIORITY}）
 * 在内置 8 套方言未命中时接管新数据库，避免误抢内置数据库。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public interface SqlDialectProvider {

    /**
     * 内置 8 套数据库方言的基准优先级。
     */
    int BUILTIN_PRIORITY = 0;

    /**
     * 建议用于覆写内置方言的高优先级常量。
     */
    int HIGH_PRIORITY = 100;

    /**
     * 外部扩展方言的默认优先级（低于内置 8 套方言，用于扩展第 9+ 种数据库）。
     */
    int DEFAULT_PRIORITY = -100;

    /**
     * 方言规范标识名称（如 {@code sqlserver} / {@code db2} / {@code gbase}）。
     *
     * @return 非空方言名称
     */
    String name();

    /**
     * 可选配置别名集合，供 {@code ateng.job.storage.dialect} 与 CLI {@code --dialect} 按名匹配。
     *
     * @return 别名集合
     */
    default Set<String> aliases() {
        return Set.of();
    }

    /**
     * 探测与别名解析优先级（数值越大优先级越高）。
     *
     * @return 优先级数值，默认 {@link #DEFAULT_PRIORITY}
     */
    default int priority() {
        return DEFAULT_PRIORITY;
    }

    /**
     * 判断当前方言提供者是否支持给定的 JDBC 探测上下文。
     *
     * @param context JDBC 产品名、版本与连接 URL 上下文
     * @return 支持时返回 {@code true}
     */
    boolean supports(DialectDetectionContext context);

    /**
     * 创建对应的 {@link SqlDialect} 实例。
     *
     * @return 方言适配器实例
     */
    SqlDialect create();
}
