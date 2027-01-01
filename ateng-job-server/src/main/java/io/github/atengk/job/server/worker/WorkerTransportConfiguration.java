package io.github.atengk.job.server.worker;

import io.github.atengk.job.admin.json.AtengJobJacksonSupport;
import io.github.atengk.job.admin.web.ScopedJsonWebMvcConfigurer;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.spi.CompositeExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.core.store.WorkflowRunStore;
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
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code ateng-job-server} 跨库 {@code /internal/worker/*} 机器传输与独立鉴权装配类。
 *
 * @author Ateng
 * @since 2026-12-29
 */
@Configuration
@EnableConfigurationProperties({WorkerAuthProperties.class, WorkerTransportProperties.class})
@ConditionalOnProperty(prefix = "ateng.job.server.worker-transport", name = "enabled", havingValue = "true")
public class WorkerTransportConfiguration {

    private static final Logger log = LoggerFactory.getLogger(WorkerTransportConfiguration.class);
    private static final int MIN_RECOMMENDED_SECRET_LENGTH = 16;
    private static final String ENV_GROUP_SECRET_PREFIX = "ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_";

    @Bean(name = "atengJobWorkerInternalJsonWebMvcConfigurer")
    @ConditionalOnMissingBean(name = "atengJobWorkerInternalJsonWebMvcConfigurer")
    public ScopedJsonWebMvcConfigurer workerInternalJsonWebMvcConfigurer() {
        return new ScopedJsonWebMvcConfigurer(
                AtengJobJacksonSupport.createCleanObjectMapper(),
                WorkerInternalControllerMarker.class::isAssignableFrom
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public WorkerMachineAuthenticator workerMachineAuthenticator(WorkerAuthProperties authProperties,
                                                                 Environment environment,
                                                                 Clock clock) {
        ResolvedWorkerAuth resolved = resolveWorkerAuth(authProperties, environment);
        resolved.envHyphenAliases().forEach((primaryKey, hyphenAlias) ->
                log.debug("已为环境变量映射的 HMAC 工作组 [{}] 自动补充连字符别名 [{}]", primaryKey, hyphenAlias));
        return new WorkerMachineAuthenticator(resolved.properties(), clock);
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
                transportProperties.getMaxLeaseDuration().toMillis(),
                transportProperties.getMaxOutputBytes(),
                engineConfig.shardingMaxShards(),
                engineConfig.shardingMaxShardPayloadBytes(),
                engineConfig.shardingDispatchBatchSize()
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
    @ConditionalOnMissingBean
    public WorkerWorkflowClientService workerWorkflowClientService(WorkflowClient workflowClient,
                                                                   WorkflowDefinitionStore workflowDefinitionStore,
                                                                   WorkflowRevisionStore workflowRevisionStore,
                                                                   WorkflowRunStore workflowRunStore,
                                                                   JobDefinitionStore definitionStore,
                                                                   JobExecutionStore executionStore,
                                                                   JobJsonCodec jsonCodec) {
        return new WorkerWorkflowClientService(
                workflowClient,
                workflowDefinitionStore,
                workflowRevisionStore,
                workflowRunStore,
                definitionStore,
                executionStore,
                jsonCodec
        );
    }

    @Bean
    ApplicationListener<ContextClosedEvent> workerLongPollShutdownHook(
            WorkerLongPollClaimService longPollClaimService) {
        // ContextClosedEvent 早于 Tomcat graceful shutdown 触发，第一时间以 200 [] 释放挂起长轮询防卡顿排空
        return event -> longPollClaimService.close();
    }

    @Bean
    ApplicationRunner workerMachineSecurityStartupGuard(WorkerAuthProperties authProperties, Environment environment) {
        ResolvedWorkerAuth resolved = resolveWorkerAuth(authProperties, environment);
        WorkerAuthProperties effectiveProperties = resolved.properties();
        return args -> {
            WorkerAuthMode mode = effectiveProperties.getMode();
            if (mode == WorkerAuthMode.NONE) {
                log.warn("""
                        \n================================================================================
                        [SECURITY WARNING] ateng-job-server /internal/worker/* 机器传输接口当前处于 NONE 免鉴权模式！
                        任意网络可达客户端均可注册处理器、认领任务或伪造终态结算，严禁暴露至生产环境！
                        生产部署请设置 ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256（推荐，按 WorkerGroup 隔离密钥）
                        或 ATENG_JOB_SERVER_WORKER_AUTH_MODE=STATIC_TOKEN（独立机器强令牌）。
                        ================================================================================""");
            } else if (mode == WorkerAuthMode.STATIC_TOKEN) {
                String token = effectiveProperties.getStaticToken();
                if (token == null || token.trim().length() < MIN_RECOMMENDED_SECRET_LENGTH) {
                    log.warn("[SECURITY WARNING] /internal/worker/* STATIC_TOKEN 长度低于建议值 {} 位，请更换高熵随机机器令牌。",
                            MIN_RECOMMENDED_SECRET_LENGTH);
                }
            } else if (mode == WorkerAuthMode.HMAC_SHA256) {
                String globalSecret = effectiveProperties.getHmac().getGlobalSecret();
                if (globalSecret != null && !globalSecret.isBlank()
                        && globalSecret.trim().length() < MIN_RECOMMENDED_SECRET_LENGTH) {
                    log.warn("[SECURITY WARNING] /internal/worker/* HMAC global-secret 长度低于建议值 {} 位。",
                            MIN_RECOMMENDED_SECRET_LENGTH);
                }
                for (String weakGroupLabel : collectWeakGroupSecretLabels(resolved)) {
                    log.warn("[SECURITY WARNING] /internal/worker/* 工作组 [{}] 的 HMAC 密钥长度低于建议值 {} 位。",
                            weakGroupLabel, MIN_RECOMMENDED_SECRET_LENGTH);
                }
            }
        };
    }

    /**
     * 合并规范配置属性与标准环境变量 {@code ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_<GROUP>}。
     *
     * <p>Spring Boot 原生 Relaxed Binding 会将下划线拆分为点号（{@code group.secrets.<group>}），无法直接绑定到含连字符的
     * {@code Map} 属性 {@code group-secrets}；此处以两阶段确定性规则显式补齐环境变量映射，确保三级优先级与配置源迭代顺序无关：
     * 规范属性精确键（YAML / CLI / {@code SPRING_APPLICATION_JSON}）&gt; 环境变量原小写键 &gt; 环境变量连字符别名（{@code _} → {@code -}）。</p>
     */
    static WorkerAuthProperties resolveEffectiveAuthProperties(WorkerAuthProperties source, Environment environment) {
        return resolveWorkerAuth(source, environment).properties();
    }

    /**
     * 执行两阶段合并并保留环境变量派生连字符别名映射，供认证器调试日志与启动期弱密钥告警去重复用。
     */
    static ResolvedWorkerAuth resolveWorkerAuth(WorkerAuthProperties source, Environment environment) {
        WorkerAuthProperties effective = new WorkerAuthProperties();
        effective.setMode(source.getMode());
        effective.setStaticToken(source.getStaticToken());
        effective.getHmac().setGlobalSecret(source.getHmac().getGlobalSecret());
        effective.getHmac().setMaxClockSkew(source.getHmac().getMaxClockSkew());
        effective.getHmac().setMaxCachedNonces(source.getHmac().getMaxCachedNonces());

        Map<String, String> mergedGroupSecrets = new LinkedHashMap<>(source.getHmac().getGroupSecrets());
        // 仅记录阶段一实际胜出的环境变量原键；若原键被规范属性遮蔽，则阶段二联动跳过别名，防止旧环境变量密钥经别名残留
        Map<String, String> winningEnvSecrets = new LinkedHashMap<>();
        Map<String, String> envHyphenAliases = new LinkedHashMap<>();

        if (environment instanceof ConfigurableEnvironment configurableEnv) {
            // 1. 阶段一：按 PropertySource 优先级收集全部环境变量原小写键（空值忽略，且不覆盖规范属性显式配置）
            for (PropertySource<?> propertySource : configurableEnv.getPropertySources()) {
                if (!(propertySource instanceof EnumerablePropertySource<?> enumerable)) {
                    continue;
                }
                for (String rawName : enumerable.getPropertyNames()) {
                    if (rawName == null || rawName.length() <= ENV_GROUP_SECRET_PREFIX.length()
                            || !rawName.regionMatches(true, 0, ENV_GROUP_SECRET_PREFIX, 0, ENV_GROUP_SECRET_PREFIX.length())) {
                        continue;
                    }
                    String groupKey = rawName.substring(ENV_GROUP_SECRET_PREFIX.length()).trim().toLowerCase(Locale.ROOT);
                    if (groupKey.isEmpty() || mergedGroupSecrets.containsKey(groupKey)) {
                        continue;
                    }
                    String resolvedValue = environment.getProperty(rawName);
                    if (resolvedValue != null && !resolvedValue.isBlank()) {
                        String trimmedValue = resolvedValue.trim();
                        mergedGroupSecrets.put(groupKey, trimmedValue);
                        winningEnvSecrets.put(groupKey, trimmedValue);
                    }
                }
            }

            // 2. 阶段二：仅为阶段一胜出且含下划线的原键补写连字符别名（不覆盖已存在的规范属性键或环境变量原键）
            for (Map.Entry<String, String> entry : winningEnvSecrets.entrySet()) {
                String primaryKey = entry.getKey();
                if (primaryKey.indexOf('_') < 0) {
                    continue;
                }
                String hyphenAlias = primaryKey.replace('_', '-');
                if (mergedGroupSecrets.containsKey(hyphenAlias)) {
                    continue;
                }
                mergedGroupSecrets.put(hyphenAlias, entry.getValue());
                envHyphenAliases.put(primaryKey, hyphenAlias);
            }
        }
        effective.getHmac().setGroupSecrets(mergedGroupSecrets);
        return new ResolvedWorkerAuth(effective, Map.copyOf(envHyphenAliases));
    }

    /**
     * 汇总长度低于安全建议阈值的 HMAC 分组标签，将同一环境变量派生的原键与连字符别名合并为单条告警项。
     */
    static List<String> collectWeakGroupSecretLabels(ResolvedWorkerAuth resolved) {
        Map<String, String> groupSecrets = resolved.properties().getHmac().getGroupSecrets();
        Map<String, String> envHyphenAliases = resolved.envHyphenAliases();
        Set<String> aliasKeys = new HashSet<>(envHyphenAliases.values());
        List<String> weakLabels = new ArrayList<>();
        for (Map.Entry<String, String> entry : groupSecrets.entrySet()) {
            String key = entry.getKey();
            if (aliasKeys.contains(key)) {
                continue;
            }
            String val = entry.getValue();
            if (val != null && val.trim().length() < MIN_RECOMMENDED_SECRET_LENGTH) {
                String hyphenAlias = envHyphenAliases.get(key);
                if (hyphenAlias != null) {
                    weakLabels.add(key + "（及别名 " + hyphenAlias + "）");
                } else {
                    weakLabels.add(key);
                }
            }
        }
        return weakLabels;
    }

    /**
     * 服务端有效机器鉴权属性及其环境变量连字符别名解析快照。
     *
     * @param properties       合并后的有效机器鉴权配置
     * @param envHyphenAliases 环境变量原小写键到其派生连字符别名的映射（仅包含实际补写生效的别名）
     */
    record ResolvedWorkerAuth(WorkerAuthProperties properties, Map<String, String> envHyphenAliases) {
    }
}
