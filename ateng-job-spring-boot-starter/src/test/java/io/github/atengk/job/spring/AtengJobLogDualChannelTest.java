package io.github.atengk.job.spring;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证日志双通道（持久化 {@link JobLogStore} + 宿主 SLF4J 镜像与生命周期诊断日志）
 * 以及同时启用 {@code mdc-bridge-enabled=true} 时的零回环、零双打行为。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class AtengJobLogDualChannelTest {

    private static final org.slf4j.Logger BIZ_LOG = LoggerFactory.getLogger("com.example.dualchannel.DemoBizJob");

    @Test
    void mirrorsContextLogsAndPrintsManualLifecycleLogsWithoutMdcLoop() throws Exception {
        String dbUrl = "jdbc:h2:mem:dual_channel_on_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        ListAppender<ILoggingEvent> engineAppender = null;
        ListAppender<ILoggingEvent> mirrorAppender = null;
        ListAppender<ILoggingEvent> bizAppender = null;

        try (ConfigurableApplicationContext ctx = startContext(dbUrl, true, true)) {
            // Spring Boot 启动时会重置 Logback LoggerContext，必须在上下文就绪后再挂载捕获 Appender
            engineAppender = attachAppender(JobEngine.class.getName());
            mirrorAppender = attachAppender("io.github.atengk.job.engine.execution.dual-channel-demo");
            bizAppender = attachAppender("com.example.dualchannel.DemoBizJob");

            JobClient jobClient = ctx.getBean(JobClient.class);
            JobLogStore logStore = ctx.getBean(JobLogStore.class);

            String execId = jobClient.enqueue(EnqueueRequest.builder("dual-channel-demo")
                    .triggerSource(TriggerSource.MANUAL)
                    .triggeredBy("operator-qa")
                    .build());

            JobExecution terminal = awaitTerminal(jobClient, execId, Duration.ofSeconds(8));
            assertThat(terminal.status().name()).isEqualTo("SUCCEEDED");

            // 1. 持久化日志应同时包含 ctx.log() 与业务 SLF4J MDC 桥接日志，且各自仅记录一次
            List<ExecutionLogEntry> stored = logStore.query(execId, 1, 0L, 100);
            assertThat(stored).extracting(ExecutionLogEntry::message)
                    .containsExactlyInAnyOrder(
                            "执行前校验完成: step=1",
                            "业务告警示例: code=W100",
                            "宿主 SLF4J 业务日志直出"
                    );

            // 2. SLF4J 镜像通道仅输出 ctx.log() 写入的条目（不含 MDC 桥接回灌，零双打、零递归）
            assertThat(mirrorAppender.list)
                    .filteredOn(ev -> ev.getFormattedMessage().contains("exec=" + execId))
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .containsExactly(
                            "[AtengJob][dual-channel-demo][exec=" + execId + "][attempt=1] 执行前校验完成: step=1",
                            "[AtengJob][dual-channel-demo][exec=" + execId + "][attempt=1] 业务告警示例: code=W100"
                    );
            assertThat(mirrorAppender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(msg -> msg.contains("宿主 SLF4J 业务日志直出"));

            // 3. 业务 SLF4J 自身日志仅输出一次
            assertThat(bizAppender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .containsExactly("宿主 SLF4J 业务日志直出");

            // 4. MANUAL 触发应输出开始与成功 INFO 生命周期摘要日志
            assertThat(engineAppender.list)
                    .filteredOn(ev -> ev.getLevel() == Level.INFO && ev.getFormattedMessage().contains(execId))
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(msg -> assertThat(msg).contains("开始执行任务").contains("source=MANUAL"))
                    .anySatisfy(msg -> assertThat(msg).contains("任务执行成功").contains("summary=dual-ok"));
        } finally {
            detachAppender(JobEngine.class.getName(), engineAppender);
            detachAppender("io.github.atengk.job.engine.execution.dual-channel-demo", mirrorAppender);
            detachAppender("com.example.dualchannel.DemoBizJob", bizAppender);
        }
    }

    @Test
    void suppressesSlf4jMirrorWhenDisabledWhileKeepingStoreAndFailureLogs() throws Exception {
        String dbUrl = "jdbc:h2:mem:dual_channel_off_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        ListAppender<ILoggingEvent> engineAppender = null;
        ListAppender<ILoggingEvent> mirrorAppender = null;

        try (ConfigurableApplicationContext ctx = startContext(dbUrl, false, false)) {
            engineAppender = attachAppender(JobEngine.class.getName());
            mirrorAppender = attachAppender("io.github.atengk.job.engine.execution.dual-channel-fail");

            JobClient jobClient = ctx.getBean(JobClient.class);
            JobLogStore logStore = ctx.getBean(JobLogStore.class);

            String execId = jobClient.enqueue(EnqueueRequest.builder("dual-channel-fail")
                    .triggerSource(TriggerSource.SCHEDULED)
                    .build());

            JobExecution terminal = awaitTerminal(jobClient, execId, Duration.ofSeconds(8));
            assertThat(terminal.status().name()).isEqualTo("FAILED");

            // 关闭 mirror-to-slf4j 后：持久化库仍有日志，但 SLF4J 镜像静默
            List<ExecutionLogEntry> stored = logStore.query(execId, 1, 0L, 100);
            assertThat(stored).extracting(ExecutionLogEntry::message)
                    .contains("即将模拟失败");
            assertThat(mirrorAppender.list).isEmpty();

            // 周期触发进入失败终态仍应输出 ERROR 生命周期日志便于排障
            assertThat(engineAppender.list)
                    .filteredOn(ev -> ev.getLevel() == Level.ERROR && ev.getFormattedMessage().contains(execId))
                    .anySatisfy(ev -> assertThat(ev.getFormattedMessage())
                            .contains("任务执行失败进入终态")
                            .contains("SIMULATED_FAIL"));
        } finally {
            detachAppender(JobEngine.class.getName(), engineAppender);
            detachAppender("io.github.atengk.job.engine.execution.dual-channel-fail", mirrorAppender);
        }
    }

    private static ConfigurableApplicationContext startContext(String dbUrl,
                                                               boolean mirrorToSlf4j,
                                                               boolean mdcBridgeEnabled) {
        return new SpringApplicationBuilder(DualChannelApp.class)
                .properties(
                        "spring.main.web-application-type=none",
                        "spring.datasource.url=" + dbUrl,
                        "spring.datasource.driver-class-name=org.h2.Driver",
                        "spring.datasource.username=sa",
                        "spring.datasource.password=",
                        "ateng.job.node-id=dual-test-node",
                        "ateng.job.schema.auto-migrate=true",
                        "ateng.job.scheduler.enabled=false",
                        "ateng.job.worker.enabled=true",
                        "ateng.job.worker.poll-min-backoff=20ms",
                        "ateng.job.worker.poll-max-backoff=80ms",
                        "ateng.job.log.flush-interval=40ms",
                        "ateng.job.log.mirror-to-slf4j=" + mirrorToSlf4j,
                        "ateng.job.log.mdc-bridge-enabled=" + mdcBridgeEnabled
                )
                .run();
    }

    private static JobExecution awaitTerminal(JobClient client, String executionId, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution snap = client.findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                return snap;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("等待执行进入终态超时: executionId=" + executionId);
    }

    private static ListAppender<ILoggingEvent> attachAppender(String loggerName) {
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachAppender(String loggerName, ListAppender<ILoggingEvent> appender) {
        if (appender == null) {
            return;
        }
        Logger logger = (Logger) LoggerFactory.getLogger(loggerName);
        logger.detachAppender(appender);
        appender.stop();
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class DualChannelApp {

        @Bean
        DualChannelJobs dualChannelJobs() {
            return new DualChannelJobs();
        }
    }

    static class DualChannelJobs {

        @AtengJob(name = "dual-channel-demo", displayName = "双通道日志演示")
        public JobResult demo(JobContext ctx) {
            ctx.log().info("执行前校验完成: step={}", 1);
            ctx.log().warn("业务告警示例: code={}", "W100");
            BIZ_LOG.info("宿主 SLF4J 业务日志直出");
            return JobResult.ok("dual-ok");
        }

        @AtengJob(name = "dual-channel-fail", displayName = "双通道失败演示", maxRetries = 0)
        public JobResult fail(JobContext ctx) {
            ctx.log().info("即将模拟失败");
            return JobResult.failed("SIMULATED_FAIL", "模拟业务失败");
        }
    }
}
