package io.github.atengk.job.storage.jdbc.migration;

import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

/**
 * 可选扩展表结构迁移提供者 SPI（基于标准 {@link java.util.ServiceLoader} 发现）。
 *
 * <p>用于将仅属于特定发行模块的可选表（例如独立 {@code ateng-job-server} 的
 * {@code SERVER_AUTH_V001} 托管 {@code AccessToken} 单表）物理隔离在核心
 * {@code ateng-job-storage-jdbc} 之外，确保纯嵌入式宿主维持最小核心表集合，
 * 同时无缝复用 {@link JdbcSchemaMigrator} 并发占位迁移与 {@link SchemaDdlExporter}
 * 全方言 DBA 导出链路。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public interface OptionalSchemaMigrationProvider {

    /**
     * 所属扩展分组标识（如 {@code server-auth}），用于命令行按组筛选导出。
     *
     * @return 非空分组名
     */
    String group();

    /**
     * 迁移版本唯一标识（写入 {@code ateng_job_schema_version.version}，如 {@code SERVER_AUTH_V001}）。
     *
     * @return 非空版本号
     */
    String version();

    /**
     * 迁移版本中文摘要描述。
     *
     * @return 非空描述
     */
    String description();

    /**
     * 按目标数据库方言加载原始 DDL 脚本文本（UTF-8）。
     *
     * @param dialect 目标方言
     * @return 完整 SQL 脚本文本
     */
    String loadScript(SqlDialect dialect);
}
