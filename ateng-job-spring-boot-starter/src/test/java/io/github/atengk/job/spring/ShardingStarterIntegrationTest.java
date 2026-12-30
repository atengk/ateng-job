package io.github.atengk.job.spring;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.SimpleShardingJobHandler;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 Spring Boot Starter 自动发现 {@code ShardingJobHandler} Bean、绑定 {@code ateng.job.sharding.*}
 * 配置并端到端执行 {@code SHARD_MAP → SHARD_TASK → SHARD_REDUCE} 闭环。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class ShardingStarterIntegrationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    AtengJobAutoConfiguration.class
            ))
            .withUserConfiguration(DemoShardingConfig.class);

    @Test
    void autoRegistersShardingBeanBindsPropertiesAndRunsThreePhasePipeline() {
        String h2Url = "jdbc:h2:mem:sharding_starter_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        contextRunner.withPropertyValues(
                        "spring.datasource.url=" + h2Url,
                        "ateng.job.console.enabled=false",
                        "ateng.job.retention.enabled=false",
                        "ateng.job.worker.poll-min-backoff=20ms",
                        "ateng.job.worker.poll-max-backoff=80ms",
                        "ateng.job.sharding.max-shards=500",
                        "ateng.job.sharding.max-shard-payload-bytes=4096",
                        "ateng.job.sharding.dispatch-batch-size=2",
                        "ateng.job.sharding.reduce-page-size=2"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    JobEngine engine = ctx.getBean(JobEngine.class);
                    JobClient client = ctx.getBean(JobClient.class);

                    assertThat(engine.config().shardingMaxShards()).isEqualTo(500);
                    assertThat(engine.config().shardingMaxShardPayloadBytes()).isEqualTo(4096);
                    assertThat(engine.config().shardingDispatchBatchSize()).isEqualTo(2);
                    assertThat(engine.config().shardingReducePageSize()).isEqualTo(2);

                    JobDefinition def = client.findDefinition("spring-sharding-demo").orElseThrow();
                    assertThat(def.executionMode()).isEqualTo(ExecutionMode.SHARDING);
                    assertThat(def.shardMaxConcurrency()).isEqualTo(2);
                    assertThat(def.shardFailFast()).isFalse();
                    assertThat(def.shardReduceOnPartialFailure()).isTrue();

                    JobExecution parent = client.triggerDefinition("spring-sharding-demo");
                    assertThat(parent.executionKind()).isEqualTo(ExecutionKind.SHARD_PARENT);

                    long deadline = System.currentTimeMillis() + 6_000L;
                    while (System.currentTimeMillis() < deadline && client.isExecutionActive(parent.id())) {
                        Thread.sleep(25L);
                    }
                    JobExecution settled = client.findExecution(parent.id()).orElseThrow();
                    assertThat(settled.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(settled.outputJson()).isEqualTo("{\"total\":15}");
                    assertThat(client.findChildExecutions(parent.id())).hasSize(7); // 1 MAP + 5 TASK + 1 REDUCE
                });
    }

    @Test
    void methodAnnotationWithShardingModeFailsFastAtStartup() {
        String h2Url = "jdbc:h2:mem:sharding_bad_anno_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class,
                        JacksonAutoConfiguration.class,
                        AtengJobAutoConfiguration.class
                ))
                .withUserConfiguration(InvalidAnnotatedShardingConfig.class)
                .withPropertyValues(
                        "spring.datasource.url=" + h2Url,
                        "ateng.job.console.enabled=false",
                        "ateng.job.retention.enabled=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("ShardingJobHandler");
                });
    }

    @Configuration
    static class InvalidAnnotatedShardingConfig {

        @AtengJob(name = "bad-sharding-method", executionMode = ExecutionMode.SHARDING)
        public JobResult invalidShardingMethod(JobContext ctx) {
            return JobResult.ok();
        }
    }

    @Configuration
    static class DemoShardingConfig {

        @Bean
        SimpleShardingJobHandler<Integer> demoShardingHandler() {
            return new SimpleShardingJobHandler<>() {
                @Override
                public String name() {
                    return "spring-sharding-demo";
                }

                @Override
                public Class<Integer> shardType() {
                    return Integer.class;
                }

                @Override
                public int shardMaxConcurrency() {
                    return 2;
                }

                @Override
                public boolean shardReduceOnPartialFailure() {
                    return true;
                }

                @Override
                public boolean reduceEnabled() {
                    return true;
                }

                @Override
                public List<Integer> map(JobContext context) {
                    return List.of(1, 2, 3, 4, 5);
                }

                @Override
                public JobResult process(ShardTaskContext<Integer> context) {
                    return JobResult.ok("item=" + context.shard(), "{\"v\":" + context.shard() + "}");
                }

                @Override
                public JobResult reduce(ShardReduceContext context) {
                    int sum = 0;
                    for (ShardResultItem item : context.collectAll()) {
                        sum += ((Number) context.parseOutput(item, java.util.Map.class).get("v")).intValue();
                    }
                    return JobResult.ok("sum=" + sum, "{\"total\":" + sum + "}");
                }
            };
        }
    }
}
