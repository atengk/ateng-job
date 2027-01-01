package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.spring.AtengJobMode;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;

/**
 * Spring Boot 启动完成后的运行态诊断摘要与嵌入式默认免鉴权安全提醒报告器。
 *
 * @author Ateng
 * @since 2026-12-28
 */
final class AtengJobStartupDiagnosticReporter {

    private static final Logger log = LoggerFactory.getLogger(AtengJobStartupDiagnosticReporter.class);

    private final SqlDialect sqlDialect;
    private final SchemaMigrationConfig migrationConfig;
    private final AtengJobProperties properties;
    private final ObjectProvider<AtengJobAuthDiagnostic> authDiagnosticProvider;
    private final boolean dedicatedDataSourceSeparated;

    AtengJobStartupDiagnosticReporter(SqlDialect sqlDialect,
                                      SchemaMigrationConfig migrationConfig,
                                      AtengJobProperties properties,
                                      ObjectProvider<AtengJobAuthDiagnostic> authDiagnosticProvider) {
        this(sqlDialect, migrationConfig, properties, authDiagnosticProvider, false);
    }

    AtengJobStartupDiagnosticReporter(SqlDialect sqlDialect,
                                      SchemaMigrationConfig migrationConfig,
                                      AtengJobProperties properties,
                                      ObjectProvider<AtengJobAuthDiagnostic> authDiagnosticProvider,
                                      boolean dedicatedDataSourceSeparated) {
        this.sqlDialect = sqlDialect;
        this.migrationConfig = migrationConfig;
        this.properties = properties;
        this.authDiagnosticProvider = authDiagnosticProvider;
        this.dedicatedDataSourceSeparated = dedicatedDataSourceSeparated;
    }

    void report(JobEngine jobEngine) {
        JobEngineConfig cfg = jobEngine.config();
        AtengJobAuthDiagnostic authDiag = authDiagnosticProvider == null ? null : authDiagnosticProvider.getIfAvailable();
        String basePath = resolveNormalizedBasePath(cfg);
        String apiPrefix = "/".equals(basePath) ? "/api/v1/**" : basePath + "/api/v1/**";
        String authMode = !cfg.consoleEnabled()
                ? "disabled"
                : (authDiag != null ? authDiag.authMode() : "non-web");

        if (cfg.consoleEnabled() && authDiag != null && authDiag.allowAllFallback()) {
            log.warn("[AtengJob][SECURITY ADVISORY] 嵌入式控制台当前回落至默认 allow-all 免鉴权模式（basePath={}），"
                            + "控制面 REST/SSE 接口未启用内置身份校验；生产环境请通过外层网关/拦截器防护 {}，"
                            + "或开启 Spring Security 软桥接（ateng.job.console.auth.spring-security.enabled=true）"
                            + "或注册自定义 AtengJobAuthProvider Bean。",
                    basePath, apiPrefix);
        }

        if (dedicatedDataSourceSeparated) {
            log.info("[AtengJob][DATASOURCE] 检测到多数据源宿主并已优先绑定专用数据源 atengJobDataSource；"
                    + "同事务入队（TransactionalEnqueue）仅对绑定该专用数据源的事务生效，"
                    + "在其他数据源 @Transactional 方法内调用 enqueue() 将以独立短事务落盘并立即触发唤醒。");
        }

        List<String> roles = new ArrayList<>(3);
        if (cfg.schedulerEnabled()) {
            roles.add("SCHEDULER");
        }
        if (cfg.workerEnabled()) {
            roles.add("WORKER");
        }
        if (cfg.consoleEnabled()) {
            roles.add("CONSOLE");
        }
        String dialectName = sqlDialect != null ? sqlDialect.name() : "unknown";
        String claimStrategy = sqlDialect != null ? sqlDialect.claimStrategy().name() : "unknown";
        boolean autoMigrate = migrationConfig == null || migrationConfig.autoMigrate();
        int registeredHandlers = jobEngine.handlerRegistry().all().size();

        String httpJobSuffix = jobEngine.handlerRegistry().find(HttpJobHandler.HANDLER_NAME)
                .filter(HttpJobHandler.class::isInstance)
                .map(HttpJobHandler.class::cast)
                .map(h -> ", httpJobEnabled=true, httpJobEnvAllowedPrefixes=" + h.config().allowedEnvPrefixes())
                .orElse("");

        AtengJobMode configuredMode = properties == null || properties.getMode() == null
                ? AtengJobMode.AUTO
                : properties.getMode();
        String runMode = "EMBEDDED(configured=" + configuredMode.configValue() + ")";

        log.info("[AtengJob] 启动完成诊断摘要: runMode={}, nodeId={}, workerGroup={}, roles={}, dialect={}, claimStrategy={}, "
                        + "autoMigrate={}, registeredHandlers={}, authMode={}, basePath={}, dedicatedDataSource={}{}",
                runMode, cfg.nodeId(), cfg.workerGroup(), roles, dialectName, claimStrategy,
                autoMigrate, registeredHandlers, authMode, basePath, dedicatedDataSourceSeparated, httpJobSuffix);
    }

    static String normalizeBasePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/ateng-job";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }

    private String resolveNormalizedBasePath(JobEngineConfig cfg) {
        if (!cfg.consoleEnabled()) {
            return "disabled";
        }
        return normalizeBasePath(properties == null ? null : properties.getConsole().getBasePath());
    }
}
