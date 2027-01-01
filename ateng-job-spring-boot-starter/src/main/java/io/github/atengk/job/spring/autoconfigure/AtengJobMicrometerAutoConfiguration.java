package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.observability.MicrometerEventDeliveryMetrics;
import io.github.atengk.job.spring.observability.MicrometerJobObservationListener;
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

import javax.sql.DataSource;

/**
 * {@code Micrometer} 核心调度指标软依赖自动装配类。
 *
 * <p>类路径移除 {@code micrometer-core} 时整体条件不生效，宿主零报错正常启动；
 * 声明 {@code afterName} 确保晚于 Actuator {@code MeterRegistry} 自动装配完成评估，
 * 且追踪桥接已独立拆至 {@code AtengJobMicrometerTracingAutoConfiguration} 以规避缺失
 * {@code micrometer-tracing} 时的反射类加载风险。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration"
        },
        before = AtengJobAutoConfiguration.class
)
@ConditionalOnClass(MeterRegistry.class)
@Conditional(EmbeddedModeCondition.class)
@ConditionalOnBean(DataSource.class)
public class AtengJobMicrometerAutoConfiguration {

    @Bean
    @ConditionalOnBean(MeterRegistry.class)
    @ConditionalOnMissingBean(MicrometerJobObservationListener.class)
    @ConditionalOnProperty(prefix = "ateng.job.metrics", name = "enabled", havingValue = "true", matchIfMissing = true)
    public MicrometerJobObservationListener atengJobMicrometerObservationListener(MeterRegistry meterRegistry) {
        return new MicrometerJobObservationListener(meterRegistry);
    }

    @Bean
    @ConditionalOnBean(MeterRegistry.class)
    @ConditionalOnMissingBean(EventDeliveryMetrics.class)
    @ConditionalOnProperty(prefix = "ateng.job.metrics", name = "enabled", havingValue = "true", matchIfMissing = true)
    public EventDeliveryMetrics atengJobMicrometerEventDeliveryMetrics(MeterRegistry meterRegistry) {
        return new MicrometerEventDeliveryMetrics(meterRegistry);
    }

    @Bean
    @ConditionalOnBean(MicrometerJobObservationListener.class)
    public SmartInitializingSingleton atengJobMicrometerEngineBinder(
            MicrometerJobObservationListener listener,
            ObjectProvider<JobEngine> jobEngineProvider) {
        return () -> {
            JobEngine engine = jobEngineProvider.getIfAvailable();
            if (engine != null) {
                listener.bindEngine(engine);
            }
        };
    }
}
