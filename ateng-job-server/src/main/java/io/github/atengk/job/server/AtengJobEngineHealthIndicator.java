package io.github.atengk.job.server;

import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.autoconfigure.AtengJobLifecycle;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

import java.util.Map;
import java.util.Objects;

/**
 * {@code ateng-job} 引擎就绪健康指示器，接入 Spring Boot Actuator {@code readiness} 探针组。
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class AtengJobEngineHealthIndicator implements HealthIndicator {

    private final AtengJobLifecycle lifecycle;
    private final JobEngine jobEngine;
    private final String authMode;
    private final Map<String, Object> activePlugins;

    public AtengJobEngineHealthIndicator(AtengJobLifecycle lifecycle,
                                         JobEngine jobEngine,
                                         String authMode) {
        this(lifecycle, jobEngine, authMode, Map.of());
    }

    public AtengJobEngineHealthIndicator(AtengJobLifecycle lifecycle,
                                         JobEngine jobEngine,
                                         String authMode,
                                         Map<String, Object> activePlugins) {
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle 不能为空");
        this.jobEngine = Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        this.authMode = authMode;
        this.activePlugins = activePlugins == null ? Map.of() : Map.copyOf(activePlugins);
    }

    @Override
    public Health health() {
        boolean healthy = lifecycle.isRunning() && jobEngine.isRunning();
        Map<String, Object> roles = Map.of(
                "scheduler", jobEngine.config().schedulerEnabled(),
                "worker", jobEngine.config().workerEnabled(),
                "console", jobEngine.config().consoleEnabled()
        );
        Health.Builder builder = healthy ? Health.up() : Health.outOfService();
        builder.withDetail("nodeId", jobEngine.config().nodeId())
                .withDetail("workerGroup", jobEngine.config().workerGroup())
                .withDetail("roles", roles)
                .withDetail("activeExecutions", jobEngine.activeExecutionCount())
                .withDetail("maxConcurrency", jobEngine.config().workerEnabled() ? jobEngine.maxConcurrency() : 0)
                .withDetail("authMode", authMode);
        if (!activePlugins.isEmpty()) {
            builder.withDetail("plugins", activePlugins);
        }
        return builder.build();
    }
}
