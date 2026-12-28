package io.github.atengk.job.spring;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.spring.annotation.AtengJob;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Boot 集成测试：验证 {@link AtengJob} 缺省策略收敛（{@code SKIP} / {@code 5000ms}）、
 * 未指定 {@code workerGroup} 时自动继承 {@code ateng.job.worker-group}（再兜底 {@code default}）
 * 以及注入的 {@link JobClient} 动态创建与调度执行闭环。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class AtengJobDefaultsAndDynamicClientTest {

    @SpringBootApplication
    static class TestApp {
        @Bean
        SampleAnnotatedJobs sampleAnnotatedJobs() {
            return new SampleAnnotatedJobs();
        }
    }

    static class SampleAnnotatedJobs {
        @AtengJob(name = "inherited-group-job")
        public JobResult inheritedGroup(JobContext ctx) {
            return JobResult.ok("inherited-ok");
        }

        @AtengJob(name = "explicit-group-job", workerGroup = "custom-group")
        public JobResult explicitGroup(JobContext ctx) {
            return JobResult.ok("explicit-ok");
        }
    }

    @Test
    void inheritsConfiguredWorkerGroupAndConvergesDefaultsForAtengJobAndDynamicClient() throws Exception {
        String dbUrl = "jdbc:h2:mem:defaults_inherit_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(TestApp.class).run(
                "--server.port=0",
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.worker-group=billing-ops",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=60ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=false"
        )) {
            JobClient client = ctx.getBean(JobClient.class);

            JobDefinition inherited = client.findDefinition(TenantScope.DEFAULT_ID, "inherited-group-job").orElseThrow();
            assertThat(inherited.workerGroup()).isEqualTo("billing-ops");
            assertThat(inherited.overlappingPolicy()).isEqualTo(OverlappingPolicy.SKIP);
            assertThat(inherited.retryBackoffMs()).isEqualTo(5_000L);
            assertThat(inherited.source()).isEqualTo(DefinitionSource.CODE);

            JobDefinition explicit = client.findDefinition(TenantScope.DEFAULT_ID, "explicit-group-job").orElseThrow();
            assertThat(explicit.workerGroup()).isEqualTo("custom-group");
            assertThat(explicit.overlappingPolicy()).isEqualTo(OverlappingPolicy.SKIP);
            assertThat(explicit.retryBackoffMs()).isEqualTo(5_000L);

            // 通过注入的 JobClient 动态创建并执行归属于 billing-ops 的任务
            JobDefinition dynamicDef = client.createDefinition(
                    CreateJobDefinitionRequest.builder("dyn-billing-task", "inherited-group-job")
                            .workerGroup("billing-ops")
                            .fixedRate(Duration.ofMinutes(5))
                            .build()
            );
            assertThat(dynamicDef.source()).isEqualTo(DefinitionSource.API);
            assertThat(dynamicDef.overlappingPolicy()).isEqualTo(OverlappingPolicy.SKIP);
            assertThat(dynamicDef.retryBackoffMs()).isEqualTo(5_000L);

            JobExecution exec = client.triggerDefinition("dyn-billing-task");
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < deadline) {
                JobExecution latest = client.findExecution(exec.id()).orElseThrow();
                if (!latest.status().isActive()) {
                    assertThat(latest.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(latest.resultSummary()).isEqualTo("inherited-ok");
                    return;
                }
                Thread.sleep(25L);
            }
            throw new AssertionError("等待动态任务执行完成超时: " + exec.id());
        }
    }

    @Test
    void fallsBackToDefaultWorkerGroupWhenGlobalPropertyNotSet() {
        String dbUrl = "jdbc:h2:mem:defaults_fallback_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (ConfigurableApplicationContext ctx = new SpringApplication(TestApp.class).run(
                "--server.port=0",
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=false"
        )) {
            JobClient client = ctx.getBean(JobClient.class);
            JobDefinition inherited = client.findDefinition("inherited-group-job").orElseThrow();
            assertThat(inherited.workerGroup()).isEqualTo(WorkerGroup.DEFAULT_NAME);
        }
    }
}
