package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.spring.observability.MicrometerTraceContextProvider;
import io.micrometer.tracing.Tracer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

import javax.sql.DataSource;

/**
 * {@code micrometer-tracing} W3C {@code trace_parent} 提取器软依赖自动装配类。
 *
 * <p>物理独立于 {@link AtengJobMicrometerAutoConfiguration}，确保宿主仅引入 {@code micrometer-core}
 * 或完全移除 {@code micrometer-tracing} 时零类加载错误。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@AutoConfiguration(
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration",
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration"
        },
        before = AtengJobAutoConfiguration.class
)
@ConditionalOnClass(name = "io.micrometer.tracing.Tracer")
@Conditional(EmbeddedModeCondition.class)
@ConditionalOnBean(DataSource.class)
public class AtengJobMicrometerTracingAutoConfiguration {

    @Bean
    @ConditionalOnBean(Tracer.class)
    @ConditionalOnMissingBean(TraceContextProvider.class)
    public TraceContextProvider atengJobMicrometerTraceContextProvider(Tracer tracer) {
        return new MicrometerTraceContextProvider(tracer);
    }
}
