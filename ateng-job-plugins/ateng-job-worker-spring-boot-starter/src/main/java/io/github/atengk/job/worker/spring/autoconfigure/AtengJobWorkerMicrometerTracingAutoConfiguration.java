package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.worker.spring.observability.WorkerMicrometerTraceContextProvider;
import io.micrometer.tracing.Tracer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 零 DB 跨库 Worker {@code micrometer-tracing} W3C {@code traceparent} 软依赖自动装配类。
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration",
                "io.github.atengk.job.spring.autoconfigure.AtengJobMicrometerTracingAutoConfiguration"
        },
        before = AtengJobWorkerAutoConfiguration.class
)
@ConditionalOnClass(name = "io.micrometer.tracing.Tracer")
@ConditionalOnProperty(prefix = "ateng.job", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AtengJobWorkerMicrometerTracingAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(type = "io.micrometer.tracing.Tracer")
    static class TracerBridgeConfiguration {

        @Bean
        @ConditionalOnMissingBean(TraceContextProvider.class)
        public TraceContextProvider atengJobWorkerMicrometerTraceContextProvider(Tracer tracer) {
            return new WorkerMicrometerTraceContextProvider(tracer);
        }
    }
}
