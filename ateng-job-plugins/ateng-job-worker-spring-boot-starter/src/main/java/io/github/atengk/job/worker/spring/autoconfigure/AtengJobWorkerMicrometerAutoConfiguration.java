package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.worker.spring.observability.WorkerMicrometerObservationListener;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * 零 DB 跨库 Worker {@code Micrometer} 指标软依赖自动装配类。
 *
 * <p>严格使用类名字符串 {@code @ConditionalOnClass(name = ...)} 与内部静态配置隔离 {@code MeterRegistry}
 * 类型解析，确保业务微服务移除 {@code micrometer-core} 时零 {@code NoClassDefFoundError} 正常启动。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
                "io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerAutoConfiguration",
                "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration"
        },
        before = AtengJobWorkerAutoConfiguration.class
)
@ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
@Conditional(WorkerModeCondition.class)
@ConditionalOnMissingBean(JobExecutionStore.class)
public class AtengJobWorkerMicrometerAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(type = "io.micrometer.core.instrument.MeterRegistry")
    @ConditionalOnProperty(prefix = "ateng.job.metrics", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class MeterRegistryBridgeConfiguration {

        @Bean
        @ConditionalOnMissingBean(
                value = WorkerMicrometerObservationListener.class,
                name = "atengJobMicrometerObservationListener")
        public WorkerMicrometerObservationListener atengJobWorkerMicrometerObservationListener(
                MeterRegistry meterRegistry) {
            return new WorkerMicrometerObservationListener(meterRegistry);
        }

        @Bean
        @ConditionalOnBean(WorkerMicrometerObservationListener.class)
        public SmartInitializingSingleton atengJobWorkerMicrometerEngineBinder(
                WorkerMicrometerObservationListener listener,
                ObjectProvider<JobEngine> jobEngineProvider) {
            return () -> {
                JobEngine engine = jobEngineProvider.getIfAvailable();
                if (engine != null) {
                    listener.bindEngine(engine);
                }
            };
        }
    }
}
