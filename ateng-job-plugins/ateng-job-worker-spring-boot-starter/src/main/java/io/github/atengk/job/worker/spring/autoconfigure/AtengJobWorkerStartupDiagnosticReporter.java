package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.spring.AtengJobMode;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Set;

/**
 * 零 DB 跨库 Worker 启动完成后的运行态诊断摘要与安全提醒报告器。
 *
 * <p>严禁输出任何明文静态令牌或 HMAC 密钥；在 {@link WorkerAuthMode#NONE} 模式下输出醒目安全告警，
 * 并显式提示跨库 {@code HttpJobClient} 无本地同事务入队（{@code TransactionalEnqueue}）语义；
 * 当业务宿主注册自定义 {@code ExecutionTransport} 时同样可输出准确的运行态摘要。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class AtengJobWorkerStartupDiagnosticReporter {

    private static final Logger log = LoggerFactory.getLogger(AtengJobWorkerStartupDiagnosticReporter.class);

    private final HttpPullTransportConfig transportConfig;
    private final AtengJobWorkerProperties properties;

    AtengJobWorkerStartupDiagnosticReporter(HttpPullTransportConfig transportConfig,
                                            AtengJobWorkerProperties properties) {
        this.transportConfig = transportConfig;
        this.properties = Objects.requireNonNull(properties, "properties 不能为空");
    }

    void report(JobEngine jobEngine) {
        String httpJobSuffix = resolveHttpJobSummary(jobEngine);
        String registrationStatus = resolveRegistrationStatus(jobEngine);
        AtengJobMode configuredMode = properties.getMode() == null ? AtengJobMode.AUTO : properties.getMode();
        String runMode = "REMOTE(configured=" + configuredMode.configValue() + ")";
        if (transportConfig == null) {
            if (jobEngine != null) {
                JobEngineConfig cfg = jobEngine.config();
                log.info("[AtengJob][Worker] 零 DB 跨库执行端启动完成诊断摘要: mode=CUSTOM_TRANSPORT, runMode={}, nodeId={}, "
                                + "workerGroup={}, registeredHandlers={}, registrationStatus={}, maxConcurrency={}, "
                                + "virtualThreads={}{}",
                        runMode, cfg.nodeId(), cfg.workerGroup(), jobEngine.handlerRegistry().all().size(),
                        registrationStatus, cfg.maxConcurrency(), cfg.virtualThreads(), httpJobSuffix);
            }
            return;
        }

        WorkerAuthMode authMode = transportConfig.authConfig().mode();
        if (authMode == WorkerAuthMode.NONE) {
            log.warn("[AtengJob][Worker][SECURITY WARNING] 跨库 Worker 当前使用 NONE 免鉴权模式连接调度中心 {}，"
                            + "仅建议用于本地开发体验；生产环境请开启 ateng.job.remote.auth.mode=HMAC_SHA256（推荐）"
                            + "或 STATIC_TOKEN。",
                    transportConfig.serverUrls());
        }

        if (jobEngine != null) {
            JobEngineConfig cfg = jobEngine.config();
            int registeredHandlers = jobEngine.handlerRegistry().all().size();
            log.info("[AtengJob][Worker] 零 DB 跨库执行端启动完成诊断摘要: mode=REMOTE_HTTP_PULL, runMode={}, nodeId={}, "
                            + "workerGroup={}, serverUrls={}, authMode={}, registeredHandlers={}, registrationStatus={}, "
                            + "maxConcurrency={}, longPollWait={}, virtualThreads={}, gzipLogs={}{}, "
                            + "note=跨库 HttpJobClient 为显式非同事务调用（如需本地同事务入队请配合 bizKey 事务提交后补偿或切换同库嵌入式 Starter）",
                    runMode, cfg.nodeId(), cfg.workerGroup(), transportConfig.serverUrls(), authMode,
                    registeredHandlers, registrationStatus, cfg.maxConcurrency(), cfg.claimLongPollWait(),
                    cfg.virtualThreads(), transportConfig.gzipLogsEnabled(), httpJobSuffix);
        } else {
            log.info("[AtengJob][Worker] 零 DB 跨库远程客户端模式启动完成诊断摘要: mode=REMOTE_CLIENT_ONLY, runMode={}, "
                            + "workerGroup={}, serverUrls={}, authMode={}, "
                            + "note=已关闭本地 Pull 执行循环，仅暴露非同事务远程 HttpJobClient",
                    runMode, transportConfig.defaultWorkerGroup(), transportConfig.serverUrls(), authMode);
        }
    }

    private static String resolveRegistrationStatus(JobEngine jobEngine) {
        if (jobEngine == null) {
            return "NONE";
        }
        Set<String> pending = jobEngine.pendingRemoteRegistrationGroups();
        if (pending.isEmpty()) {
            return "REGISTERED";
        }
        return "DEFERRED_PENDING_RETRY(pendingGroups=" + pending + ")";
    }

    private static String resolveHttpJobSummary(JobEngine jobEngine) {
        if (jobEngine == null) {
            return "";
        }
        return jobEngine.handlerRegistry().find(HttpJobHandler.HANDLER_NAME)
                .filter(HttpJobHandler.class::isInstance)
                .map(HttpJobHandler.class::cast)
                .map(h -> ", httpJobEnabled=true, httpJobEnvAllowedPrefixes=" + h.config().allowedEnvPrefixes())
                .orElse("");
    }
}
