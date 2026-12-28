package io.github.atengk.job.e2e;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.spring.annotation.AtengJob;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 接缝 3 Playwright E2E 专用测试后端启动夹具（仅位于 {@code src/test/java}，绝不进入生产 JAR）。
 *
 * <p>刻意置于独立包 {@code io.github.atengk.job.e2e} 且仅使用
 * {@link SpringBootConfiguration} + {@link EnableAutoConfiguration}，防止被同模块
 * {@code io.github.atengk.job.spring} 下的集成测试组件扫描误载入。挂载在非根
 * {@code context-path=/biz-app} 与自定义 {@code base-path=/ops-job}，内置强类型 DTO 任务
 * {@code order-dispatch} 与数据库孤儿定义 {@code legacy-orphan-report}，并支持通过
 * {@code Authorization: Bearer e2e-readonly} 切换只读权限主体。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
@SpringBootConfiguration
@EnableAutoConfiguration
public class ConsoleE2eServerMain {

    public record OrderDispatchParam(
            @NotBlank
            @Size(min = 3, max = 32)
            @JsonPropertyDescription("业务订单编号")
            String orderNo,
            @Min(1)
            @Max(100)
            @JsonPropertyDescription("失败重试上限")
            int retryLimit,
            @Email
            @JsonPropertyDescription("结果通知邮箱")
            String notifyEmail
    ) {
    }

    static class SampleE2eJobs {

        @AtengJob(
                name = "order-dispatch",
                displayName = "订单派发任务",
                description = "用于 E2E 动态 Schema 表单与 Cron 预览验证",
                cron = "0 */10 * * * *",
                zoneId = "Asia/Shanghai"
        )
        public JobResult dispatch(JobContext ctx, OrderDispatchParam param) {
            ctx.log().info("E2E 派发订单: orderNo={}", param == null ? "none" : param.orderNo());
            return JobResult.ok("dispatched:" + (param == null ? "empty" : param.orderNo()));
        }
    }

    @Bean
    SampleE2eJobs sampleE2eJobs() {
        return new SampleE2eJobs();
    }

    @Bean
    AtengJobAuthProvider e2eAuthProvider() {
        return request -> {
            String auth = request.getHeader("Authorization");
            if (auth != null && auth.trim().equals("Bearer e2e-readonly")) {
                return Optional.of(new JobPrincipal(
                        "readonly-user", "只读访客", Set.of(JobPermission.READ), Set.of()));
            }
            return Optional.of(new JobPrincipal(
                    "e2e-admin", "E2E 管理员", JobPermission.all(), Set.of()));
        };
    }

    @Bean
    ApplicationRunner seedOrphanDefinition(JobDefinitionStore definitionStore, Clock clock) {
        return args -> {
            long now = clock.millis();
            JobDefinition orphan = new JobDefinition(
                    new UuidV7Generator(clock).generate(),
                    TenantScope.DEFAULT_ID,
                    "legacy-orphan-report",
                    WorkerGroup.DEFAULT_NAME,
                    "deleted-legacy-handler",
                    "历史孤儿报表任务",
                    "代码中已移除对应 JobHandler，控制台应高亮提示",
                    TriggerType.MANUAL,
                    "{}",
                    null,
                    null,
                    OverlappingPolicy.SKIP,
                    MisfirePolicy.IGNORE,
                    60_000L,
                    0,
                    0,
                    0,
                    0,
                    10_000L,
                    1,
                    0L,
                    true,
                    null,
                    null,
                    0,
                    1,
                    300_000L,
                    null,
                    0,
                    null,
                    DefinitionSource.CONSOLE,
                    "seed",
                    0L,
                    now,
                    now
            );
            definitionStore.insertIfAbsent(orphan);
        };
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getProperty("e2e.port", "18088"));
        String dbUrl = "jdbc:h2:mem:ateng_job_e2e_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        SpringApplication.run(ConsoleE2eServerMain.class,
                "--server.port=" + port,
                "--server.servlet.context-path=/biz-app",
                "--spring.datasource.url=" + dbUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.poll-min-backoff=40ms",
                "--ateng.job.worker.poll-max-backoff=100ms",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=true",
                "--ateng.job.console.base-path=/ops-job");
    }
}
