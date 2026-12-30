package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DefinitionRevisionSnapshot} 与字段级 Diff 计算单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class DefinitionRevisionSnapshotTest {

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void capturesAllManagedConfigFieldsExcludingRuntimeCountersAndSupportsJsonRoundTrip() {
        JobDefinition definition = new JobDefinition(
                "def-1",
                "tenant-a",
                "daily-report",
                "orders",
                "report-handler",
                "每日报表",
                "生成财务日报",
                TriggerType.CRON,
                "{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"Asia/Shanghai\"}",
                "{\"currency\":\"CNY\"}",
                "{\"type\":\"object\"}",
                OverlappingPolicy.QUEUE,
                MisfirePolicy.FIRE_ONCE,
                120_000L,
                4,
                10,
                3,
                2,
                15_000L,
                2,
                60_000L,
                true,
                1_700_000_000_000L,
                1_699_999_000_000L,
                5,
                3,
                600_000L,
                1_699_998_000_000L,
                2,
                "cn-holidays-2026",
                DefinitionSource.CONSOLE,
                "alice",
                7L,
                1_600_000_000_000L,
                1_699_999_500_000L,
                ExecutionMode.SHARDING,
                8,
                true,
                true
        );

        DefinitionRevisionSnapshot snapshot = DefinitionRevisionSnapshot.from(definition);
        String json = jsonCodec.toJson(snapshot);
        DefinitionRevisionSnapshot restored = jsonCodec.fromJson(json, DefinitionRevisionSnapshot.class);

        assertThat(restored).isEqualTo(snapshot);
        assertThat(restored.executionMode()).isEqualTo(ExecutionMode.SHARDING);
        assertThat(restored.shardMaxConcurrency()).isEqualTo(8);
        assertThat(restored.shardFailFast()).isTrue();
        assertThat(restored.shardReduceOnPartialFailure()).isTrue();
        assertThat(restored.calendarKey()).isEqualTo("cn-holidays-2026");
        assertThat(json)
                .doesNotContain("nextFireAt")
                .doesNotContain("lastFireAt")
                .doesNotContain("runningCount")
                .doesNotContain("consecutiveFailures")
                .doesNotContain("lastAlertAt")
                .doesNotContain("suppressedAlertCount");
    }

    @Test
    void computesAccurateFieldLevelDiffForCreateUpdateAndRollbackAndIgnoresUnchangedFields() {
        DefinitionRevisionSnapshot v1 = new DefinitionRevisionSnapshot(
                "default",
                "demo-handler",
                "原始任务",
                "初版说明",
                TriggerType.CRON,
                "{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"UTC\"}",
                "{\"batch\":10}",
                null,
                OverlappingPolicy.SKIP,
                MisfirePolicy.IGNORE,
                60_000L,
                0,
                0,
                0,
                5_000L,
                1,
                0L,
                true,
                1,
                300_000L,
                null,
                ExecutionMode.CLUSTER
        );

        // CREATE: before 为 null，仅记录所有非 null 初始字段且 before 均为 null
        DefinitionRevisionDiff createDiff = DefinitionRevisionSnapshot.diff(null, v1);
        assertThat(createDiff.changes())
                .extracting(DefinitionRevisionDiffItem::field)
                .contains("workerGroup", "handlerName", "triggerType", "enabled", "executionMode")
                .doesNotContain("paramsSchema", "calendarKey");
        assertThat(createDiff.changes()).allSatisfy(item -> assertThat(item.before()).isNull());

        // UPDATE: 修改 triggerConfig、maxRetries、calendarKey、executionMode 并清空 description
        DefinitionRevisionSnapshot v2 = new DefinitionRevisionSnapshot(
                "default",
                "demo-handler",
                "原始任务",
                null,
                TriggerType.CRON,
                "{\"cron\":\"0 30 9 * * *\",\"zoneId\":\"UTC\"}",
                "{\"batch\":10}",
                null,
                OverlappingPolicy.SKIP,
                MisfirePolicy.IGNORE,
                60_000L,
                0,
                0,
                3,
                5_000L,
                1,
                0L,
                true,
                1,
                300_000L,
                "cn-holidays-2026",
                ExecutionMode.SHARDING,
                16,
                true,
                true
        );

        DefinitionRevisionDiff updateDiff = DefinitionRevisionSnapshot.diff(v1, v2);
        assertThat(updateDiff.changes()).containsExactly(
                new DefinitionRevisionDiffItem("description", "初版说明", null),
                new DefinitionRevisionDiffItem(
                        "triggerConfig",
                        "{\"cron\":\"0 0 9 * * *\",\"zoneId\":\"UTC\"}",
                        "{\"cron\":\"0 30 9 * * *\",\"zoneId\":\"UTC\"}"),
                new DefinitionRevisionDiffItem("maxRetries", "0", "3"),
                new DefinitionRevisionDiffItem("calendarKey", null, "cn-holidays-2026"),
                new DefinitionRevisionDiffItem("executionMode", "CLUSTER", "SHARDING"),
                new DefinitionRevisionDiffItem("shardMaxConcurrency", "0", "16"),
                new DefinitionRevisionDiffItem("shardFailFast", "false", "true"),
                new DefinitionRevisionDiffItem("shardReduceOnPartialFailure", "false", "true")
        );

        // Diff JSON 经 DefaultJobJsonCodec 双向往返无损
        String diffJson = jsonCodec.toJson(updateDiff);
        DefinitionRevisionDiff restoredDiff = jsonCodec.fromJson(diffJson, DefinitionRevisionDiff.class);
        assertThat(restoredDiff).isEqualTo(updateDiff);

        // 无变更时返回空变更列表
        assertThat(DefinitionRevisionSnapshot.diff(v2, v2).changes()).isEqualTo(List.of());
    }
}
