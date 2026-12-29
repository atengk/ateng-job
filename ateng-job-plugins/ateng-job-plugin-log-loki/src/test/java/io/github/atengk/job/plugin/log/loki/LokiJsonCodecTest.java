package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.LogLevel;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link LokiJsonCodec} Loki 3.0+ Structured Metadata 编码、低基数分组、单调纳秒时间戳、
 * QueryRange/Tail 双向格式解析与 LogQL 防注入转义单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class LokiJsonCodecTest {

    @Test
    void encodesLowCardinalityLabelsAndStructuredMetadataWithMonotonicNanos() {
        long sameMs = 1_735_468_800_123L;
        List<LokiJsonCodec.PushItem> items = List.of(
                new LokiJsonCodec.PushItem(
                        new ExecutionLogEntry("exec-1", 1, 2, "tenant-a", LogLevel.WARN, sameMs, "line \"2\"\nwith slash\\"),
                        "orders"),
                new LokiJsonCodec.PushItem(
                        new ExecutionLogEntry("exec-1", 1, 1, "tenant-a", LogLevel.INFO, sameMs, "line 1"),
                        "orders"),
                new LokiJsonCodec.PushItem(
                        new ExecutionLogEntry("exec-2", 1, 1, "tenant-b", LogLevel.ERROR, sameMs, "billing err"),
                        "billing")
        );

        String pushJson = LokiJsonCodec.encodePushPayload("ateng-job", "default", items);

        // 1. Stream Labels 严守低基数：绝不将 execution_id/attempt/seq/level 放进 stream 对象
        assertThat(pushJson)
                .contains("\"stream\":{\"service\":\"ateng-job\",\"tenant_id\":\"tenant-a\",\"worker_group\":\"orders\"}")
                .contains("\"stream\":{\"service\":\"ateng-job\",\"tenant_id\":\"tenant-b\",\"worker_group\":\"billing\"}");
        // 2. 高基数字段全部位于 values 三元组第 3 个 Structured Metadata JSON 对象中（全字符串值）
        assertThat(pushJson)
                .contains("\"execution_id\":\"exec-1\",\"attempt\":\"1\",\"seq\":\"1\",\"level\":\"INFO\",\"logged_at_ms\":\"1735468800123\"")
                .contains("\"execution_id\":\"exec-1\",\"attempt\":\"1\",\"seq\":\"2\",\"level\":\"WARN\",\"logged_at_ms\":\"1735468800123\"");
        // 3. 同毫秒内 seq=1 先于 seq=2 且纳秒时间戳严格递增
        int idxSeq1 = pushJson.indexOf("\"1735468800123000001\"");
        int idxSeq2 = pushJson.indexOf("\"1735468800123000002\"");
        assertThat(idxSeq1).isPositive();
        assertThat(idxSeq2).isGreaterThan(idxSeq1);

        // 4. 用 parseTailMessage 反向解析校验往返无损（含转义引号、换行、反斜杠）
        LokiJsonCodec.ParsedLokiBatch roundTrip = LokiJsonCodec.parseTailMessage(pushJson, null);
        assertThat(roundTrip.rawEntryCount()).isEqualTo(3);
        assertThat(roundTrip.entries()).extracting(ExecutionLogEntry::message)
                .containsExactly("line 1", "line \"2\"\nwith slash\\", "billing err");
        assertThat(roundTrip.entries()).extracting(ExecutionLogEntry::loggedAt)
                .containsOnly(sameMs);
    }

    @Test
    void parsesQueryRangeWithMergedStreamMetadataAndEscapesLogQlSafely() {
        // 模拟 Loki 3.x query_range 返回格式：Structured Metadata 被合并到每个 result[].stream 对象中
        String queryRangeJson = """
                {
                  "status": "success",
                  "data": {
                    "resultType": "streams",
                    "result": [
                      {
                        "stream": {
                          "service": "ateng-job",
                          "tenant_id": "t1",
                          "worker_group": "orders",
                          "execution_id": "exec-99",
                          "attempt": "2",
                          "seq": "5",
                          "level": "ERROR",
                          "logged_at_ms": "1735468800500"
                        },
                        "values": [
                          ["1735468800500000005", "boom \\u4e2d\\u6587"]
                        ]
                      }
                    ]
                  }
                }
                """;

        LokiJsonCodec.ParsedLokiBatch parsed = LokiJsonCodec.parseQueryRangeResponse(queryRangeJson, "exec-99");
        assertThat(parsed.rawEntryCount()).isEqualTo(1);
        assertThat(parsed.maxTsNs()).isEqualTo(1_735_468_800_500_000_005L);
        assertThat(parsed.entries()).hasSize(1);
        ExecutionLogEntry entry = parsed.entries().get(0);
        assertThat(entry.executionId()).isEqualTo("exec-99");
        assertThat(entry.attempt()).isEqualTo(2);
        assertThat(entry.seq()).isEqualTo(5L);
        assertThat(entry.tenantId()).isEqualTo("t1");
        assertThat(entry.level()).isEqualTo(LogLevel.ERROR);
        assertThat(entry.loggedAt()).isEqualTo(1_735_468_800_500L);
        assertThat(entry.message()).isEqualTo("boom 中文");

        // LogQL 特殊字符严格转义，防注入
        String logQl = LokiJsonCodec.buildLogQl("ateng-job", "t\"1", "grp\\a", "exec\"|malicious", 2);
        assertThat(logQl).isEqualTo(
                "{service=\"ateng-job\", tenant_id=\"t\\\"1\", worker_group=\"grp\\\\a\"} | execution_id = \"exec\\\"|malicious\" | attempt = \"2\"");
    }

    @Test
    void enforcesCrossBatchMonotonicWatermarksHandlesNullLevelAndBlocksDeepJsonNesting() {
        long t0 = 1_735_468_800_123L;
        // 批次 1 与批次 2 落在同一毫秒甚至出现微小回拨，跨批次流高水位仍须严格递增且容忍 null LogLevel
        LokiJsonCodec.EncodedPushPayload batch1 = LokiJsonCodec.encodePushPayloadWithWatermarks(
                "ateng-job", "default",
                List.of(new LokiJsonCodec.PushItem(
                        new ExecutionLogEntry("exec-w", 1, 1, "t1", null, t0, "first"), "orders")),
                Map.of());
        String streamId = LokiJsonCodec.streamKeyId("t1", "orders");
        long ts1 = batch1.streamMaxTsNs().get(streamId);
        assertThat(batch1.json()).contains("\"level\":\"INFO\"");

        LokiJsonCodec.EncodedPushPayload batch2 = LokiJsonCodec.encodePushPayloadWithWatermarks(
                "ateng-job", "default",
                List.of(new LokiJsonCodec.PushItem(
                        new ExecutionLogEntry("exec-w", 2, 1, "t1", LogLevel.WARN, t0 - 50L, "clock-skew-back"), "orders")),
                batch1.streamMaxTsNs());
        long ts2 = batch2.streamMaxTsNs().get(streamId);
        assertThat(ts2).isGreaterThan(ts1);

        // 超过 MAX_JSON_DEPTH(64) 的恶意深嵌套 JSON 必须快速抛 IllegalArgumentException 防 StackOverflowError
        String deepNested = "[".repeat(80) + "]".repeat(80);
        assertThatThrownBy(() -> LokiJsonCodec.parseTailMessage(deepNested, "exec-w"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("嵌套深度");
    }
}
