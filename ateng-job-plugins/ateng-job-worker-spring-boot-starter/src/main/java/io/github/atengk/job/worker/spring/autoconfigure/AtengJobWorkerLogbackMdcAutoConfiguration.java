package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.worker.spring.logging.WorkerLogbackMdcBridge;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * 零 DB 跨库 Worker 可选轻量 Logback MDC 日志桥接自动装配类（默认关闭，仅显式配置
 * {@code ateng.job.log.mdc-bridge-enabled=true} 且存在 Logback 时激活）。
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(
        afterName = {
                "io.github.atengk.job.spring.autoconfigure.AtengJobLogbackMdcAutoConfiguration",
                "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration"
        },
        before = AtengJobWorkerAutoConfiguration.class
)
@ConditionalOnClass(name = "ch.qos.logback.classic.LoggerContext")
@Conditional(WorkerModeCondition.class)
@ConditionalOnMissingBean(JobExecutionStore.class)
public class AtengJobWorkerLogbackMdcAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "ateng.job.log", name = "mdc-bridge-enabled", havingValue = "true")
    static class LogbackBridgeConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = {"atengJobLogbackMdcBridge", "atengJobWorkerLogbackMdcBridge"})
        public WorkerLogbackMdcBridge atengJobWorkerLogbackMdcBridge() {
            return new WorkerLogbackMdcBridge();
        }
    }
}
