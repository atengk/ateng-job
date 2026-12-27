package io.github.atengk.job.storage.jdbc.migration;

/**
 * {@link JdbcSchemaMigrator} 运行配置，支持 {@code ateng.job.schema.auto-migrate=false} 彻底禁用自动 DDL。
 *
 * @param autoMigrate 是否在启动期自动执行幂等建表迁移（默认 {@code true}）
 * @author Ateng
 * @since 2026-12-27
 */
public record SchemaMigrationConfig(boolean autoMigrate) {

    /**
     * 禁用/启用自动建表迁移的标准系统属性键。
     */
    public static final String PROPERTY_AUTO_MIGRATE = "ateng.job.schema.auto-migrate";

    private static final SchemaMigrationConfig ENABLED = new SchemaMigrationConfig(true);
    private static final SchemaMigrationConfig DISABLED = new SchemaMigrationConfig(false);

    public static SchemaMigrationConfig enabled() {
        return ENABLED;
    }

    public static SchemaMigrationConfig disabled() {
        return DISABLED;
    }

    /**
     * 从 JVM 系统属性 {@value #PROPERTY_AUTO_MIGRATE} 读取开关（未设置时默认 {@code true}）。
     *
     * @return 解析后的迁移配置
     */
    public static SchemaMigrationConfig fromSystemProperties() {
        String raw = System.getProperty(PROPERTY_AUTO_MIGRATE);
        if (raw == null || raw.isBlank()) {
            return ENABLED;
        }
        return Boolean.parseBoolean(raw.trim()) ? ENABLED : DISABLED;
    }
}
