package io.github.atengk.job.server.token;

import io.github.atengk.job.core.exception.SchemaMigrationException;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.OptionalSchemaMigrationProvider;
import io.github.atengk.job.storage.jdbc.migration.SchemaDdlExporter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;

/**
 * 独立 {@code ateng-job-server} 专属单表 {@code ateng_job_access_token} 的 9 方言可选迁移提供者（ADR-0014）。
 *
 * <p>物理隔离在 {@code ateng-job-server} 模块内并通过 {@code META-INF/services} 暴露给
 * {@link SchemaDdlExporter}，确保纯嵌入式宿主维持 12 张核心调度表零新增，
 * 同时支持自定义 {@code SqlDialectProvider} 覆写或自动回退 {@code ansi} 标准模板。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class ServerAuthSchemaMigrationProvider implements OptionalSchemaMigrationProvider {

    public static final String VERSION = "SERVER_AUTH_V001";
    public static final String DESCRIPTION = "初始化独立 ateng-job-server 托管 AccessToken 单表结构";
    private static final String RESOURCE_PREFIX = "io/github/atengk/job/server/auth/migration/";
    private static final String SCRIPT_FILE_NAME = VERSION + "__server_access_token.sql";

    @Override
    public String group() {
        return SchemaDdlExporter.GROUP_SERVER_AUTH;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public String description() {
        return DESCRIPTION;
    }

    @Override
    public String loadScript(SqlDialect dialect) {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        Optional<String> inline = dialect.loadDdlScript(VERSION);
        if (inline != null && inline.isPresent() && !inline.get().isBlank()) {
            return inline.get();
        }
        String dialectPath = RESOURCE_PREFIX + dialect.name() + "/" + SCRIPT_FILE_NAME;
        String content = readClasspathResource(dialectPath);
        if (content != null) {
            return content;
        }
        // 自定义第三方 SqlDialectProvider 缺省回退至通用 ANSI SQL 模板
        String fallbackPath = RESOURCE_PREFIX + "ansi/" + SCRIPT_FILE_NAME;
        String fallback = readClasspathResource(fallbackPath);
        if (fallback == null) {
            throw new SchemaMigrationException("未找到 SERVER_AUTH_V001 迁移脚本资源: " + dialectPath);
        }
        return fallback;
    }

    private static String readClasspathResource(String resourcePath) {
        ClassLoader cl = ServerAuthSchemaMigrationProvider.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return null;
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new SchemaMigrationException("读取 SERVER_AUTH_V001 迁移脚本失败: " + resourcePath, ex);
        }
    }
}
