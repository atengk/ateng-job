package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.WorkerGroup;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JobHandlerRegistry} 缺省工作组继承与按组筛选行为测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class JobHandlerRegistryTest {

    @Test
    void resolvesBlankOrNullHandlerWorkerGroupToEngineDefaultAndRespectsExplicitOverride() {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        SimpleJobHandler defaultHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "default-handler";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };
        SimpleJobHandler nullGroupHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "null-group-handler";
            }

            @Override
            public String workerGroup() {
                return null;
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };
        SimpleJobHandler explicitHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "explicit-handler";
            }

            @Override
            public String workerGroup() {
                return "  analytics  ";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };

        registry.register(defaultHandler);
        registry.register(nullGroupHandler);
        registry.register(explicitHandler);

        assertThat(defaultHandler.workerGroup()).isEmpty();
        assertThat(JobHandlerRegistry.resolveWorkerGroup(defaultHandler, "batch")).isEqualTo("batch");
        assertThat(JobHandlerRegistry.resolveWorkerGroup(nullGroupHandler, "batch")).isEqualTo("batch");
        assertThat(JobHandlerRegistry.resolveWorkerGroup(defaultHandler, "  ")).isEqualTo(WorkerGroup.DEFAULT_NAME);
        assertThat(JobHandlerRegistry.resolveWorkerGroup(explicitHandler, "batch")).isEqualTo("analytics");

        assertThat(registry.handlerNamesForGroup("batch", "batch"))
                .containsExactlyInAnyOrder("default-handler", "null-group-handler");
        assertThat(registry.handlerNamesForGroup("analytics", "batch"))
                .containsExactly("explicit-handler");
        // 无引擎上下文的单参重载继续向后兼容，将缺省处理器归入 default 组
        assertThat(registry.handlerNamesForGroup(WorkerGroup.DEFAULT_NAME))
                .containsExactlyInAnyOrder("default-handler", "null-group-handler");
    }
}
