package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.spi.CompositeExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.transport.http.protocol.WorkerAuthMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * {@code ateng-job-server} 跨库 {@code /internal/worker/*} 机器传输与独立鉴权装配类。
 *
 * @author Ateng
 * @since 2026-12-29
 */
@Configuration
@EnableConfigurationProperties({WorkerAuthProperties.class, WorkerTransportProperties.class})
@ConditionalOnProperty(prefix = "ateng.job.server.worker-transport", name = "enabled", havingValue = "true", matchIfMissing = true)
public class WorkerTransportConfiguration {

    private static final Logger log = LoggerFactory.getLogger(WorkerTransportConfiguration.class);
    private static final int MIN_RECOMMENDED_SECRET_LENGTH = 16;

    @Bean
    @ConditionalOnMissingBean
    public WorkerMachineAuthenticator workerMachineAuthenticator(WorkerAuthProperties authProperties, Clock clock) {
        return new WorkerMachineAuthenticator(authProperties, clock);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public WorkerLongPollClaimService workerLongPollClaimService(Clock clock,
                                                                 ScheduleWakeupNotifier wakeupNotifier,
                                                                 WorkerTransportProperties transportProperties,
                                                                 JobEngineConfig engineConfig) {
        return new WorkerLongPollClaimService(
                clock,
                wakeupNotifier,
                transportProperties.getDefaultLongPollWait(),
                transportProperties.getMaxLongPollWait(),
                transportProperties.getMaxActiveLongPolls(),
                engineConfig.virtualThreads()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkerTransportService workerTransportService(Clock clock,
                                                         ExecutionTransport executionTransport,
                                                         JobDefinitionStore definitionStore,
                                                         JobExecutionStore executionStore,
                                                         WorkerNodeStore workerNodeStore,
                                                         ObjectProvider<DefinitionRevisionStore> definitionRevisionStoreProvider,
                                                         ScheduleWakeupNotifier wakeupNotifier,
                                                         ObjectProvider<ExecutionEventSink> eventSinks,
                                                         JobJsonCodec jsonCodec,
                                                         WorkerLongPollClaimService longPollClaimService,
                                                         JobEngineConfig engineConfig,
                                                         WorkerTransportProperties transportProperties) {
        List<ExecutionEventSink> sinks = eventSinks.orderedStream().toList();
        return new WorkerTransportService(
                clock,
                executionTransport,
                definitionStore,
                executionStore,
                workerNodeStore,
                definitionRevisionStoreProvider.getIfAvailable(DefinitionRevisionStore::noop),
                wakeupNotifier,
                CompositeExecutionEventSink.of(sinks),
                jsonCodec,
                longPollClaimService,
                engineConfig.leaseDuration().toMillis(),
                transportProperties.getMinLeaseDuration().toMillis(),
                transportProperties.getMaxLeaseDuration().toMillis()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkerClientService workerClientService(JobClient jobClient,
                                                   JobDefinitionStore definitionStore,
                                                   JobExecutionStore executionStore,
                                                   WorkerNodeStore workerNodeStore,
                                                   JobJsonCodec jsonCodec) {
        return new WorkerClientService(jobClient, definitionStore, executionStore, workerNodeStore, jsonCodec);
    }

    @Bean
    ApplicationListener<ContextClosedEvent> workerLongPollShutdownHook(
            WorkerLongPollClaimService longPollClaimService) {
        // ContextClosedEvent 早于 Tomcat graceful shutdown 触发，第一时间以 200 [] 释放挂起长轮询防卡顿排空
        return event -> longPollClaimService.close();
    }

    @Bean
    ApplicationRunner workerMachineSecurityStartupGuard(WorkerAuthProperties authProperties) {
        return args -> {
            WorkerAuthMode mode = authProperties.getMode();
            if (mode == WorkerAuthMode.NONE) {
                log.warn("""
                        \n================================================================================
                        [SECURITY WARNING] ateng-job-server /internal/worker/* 机器传输接口当前处于 NONE 免鉴权模式！
                        任意网络可达客户端均可注册处理器、认领任务或伪造终态结算，严禁暴露至生产环境！
                        生产部署请设置 ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256（推荐，按 WorkerGroup 隔离密钥）
                        或 ATENG_JOB_SERVER_WORKER_AUTH_MODE=STATIC_TOKEN（独立机器强令牌）。
                        ================================================================================""");
            } else if (mode == WorkerAuthMode.STATIC_TOKEN) {
                String token = authProperties.getStaticToken();
                if (token == null || token.trim().length() < MIN_RECOMMENDED_SECRET_LENGTH) {
                    log.warn("[SECURITY WARNING] /internal/worker/* STATIC_TOKEN 长度低于建议值 {} 位，请更换高熵随机机器令牌。",
                            MIN_RECOMMENDED_SECRET_LENGTH);
                }
            } else if (mode == WorkerAuthMode.HMAC_SHA256) {
                String globalSecret = authProperties.getHmac().getGlobalSecret();
                if (globalSecret != null && !globalSecret.isBlank()
                        && globalSecret.trim().length() < MIN_RECOMMENDED_SECRET_LENGTH) {
                    log.warn("[SECURITY WARNING] /internal/worker/* HMAC global-secret 长度低于建议值 {} 位。",
                            MIN_RECOMMENDED_SECRET_LENGTH);
                }
                for (Map.Entry<String, String> entry : authProperties.getHmac().getGroupSecrets().entrySet()) {
                    String val = entry.getValue();
                    if (val != null && val.trim().length() < MIN_RECOMMENDED_SECRET_LENGTH) {
                        log.warn("[SECURITY WARNING] /internal/worker/* 工作组 [{}] 的 HMAC 密钥长度低于建议值 {} 位。",
                                entry.getKey(), MIN_RECOMMENDED_SECRET_LENGTH);
                    }
                }
            }
        };
    }
}
