package io.github.atengk.job.admin.sse;

import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.spi.JobJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SseLogFrameEncoder} SSE 帧格式契约测试：覆盖 {@code log}、{@code heartbeat}、{@code end} 三类事件。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class SseLogFrameEncoderTest {

    private final JobJsonCodec jsonCodec = createJsonCodec();
    private final SseLogFrameEncoder encoder = new SseLogFrameEncoder(jsonCodec);

    @Test
    void encodesSingleLogEventWithAttemptSeqIdAndStructuredPayload() {
        ExecutionLogEntry entry = new ExecutionLogEntry(
                "exec-1", 1, 42L, "tenant-a", LogLevel.INFO, 1735286400123L, "hello");

        String frame = encoder.encodeLog(entry);

        assertThat(frame).isEqualTo(
                "id: 1:42\n"
                        + "event: log\n"
                        + "data: {\"attempt\":1,\"seq\":42,\"ts\":1735286400123,\"level\":\"INFO\",\"message\":\"hello\"}\n"
                        + "\n"
        );
    }

    @Test
    void encodesLogBatchAsIndependentSequentialFramesAndEscapesNewlines() {
        List<ExecutionLogEntry> entries = List.of(
                new ExecutionLogEntry("exec-1", 1, 1L, "default", LogLevel.INFO, 100L, "line1\nline2\r\n\"quoted\""),
                new ExecutionLogEntry("exec-1", 2, 1L, "default", LogLevel.ERROR, 200L, "retry-boom")
        );

        String frames = encoder.encodeLogBatch(entries);

        assertThat(frames).isEqualTo(
                "id: 1:1\n"
                        + "event: log\n"
                        + "data: {\"attempt\":1,\"seq\":1,\"ts\":100,\"level\":\"INFO\",\"message\":\"line1\\nline2\\r\\n\\\"quoted\\\"\"}\n"
                        + "\n"
                        + "id: 2:1\n"
                        + "event: log\n"
                        + "data: {\"attempt\":2,\"seq\":1,\"ts\":200,\"level\":\"ERROR\",\"message\":\"retry-boom\"}\n"
                        + "\n"
        );
    }

    @Test
    void encodesHeartbeatAndEndWithoutIdFieldToPreserveLastEventId() {
        String heartbeat = encoder.encodeHeartbeat(1735286415000L);
        assertThat(heartbeat).isEqualTo(
                "event: heartbeat\n"
                        + "data: {\"ts\":1735286415000}\n"
                        + "\n"
        );
        assertThat(heartbeat).doesNotContain("id:");

        String end = encoder.encodeEnd("exec-1", JobExecutionStatus.SUCCEEDED, 2, 5L);
        assertThat(end).isEqualTo(
                "event: end\n"
                        + "data: {\"executionId\":\"exec-1\",\"status\":\"SUCCEEDED\",\"lastAttempt\":2,\"lastSeq\":5}\n"
                        + "\n"
        );
        assertThat(end).doesNotContain("id:");
    }

    private static JobJsonCodec createJsonCodec() {
        // admin-api 模块不依赖 starter，直接构造极简 Jackson 适配器校验编码输出
        return new JobJsonCodec() {
            private final com.fasterxml.jackson.databind.ObjectMapper mapper =
                    new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();

            @Override
            public String toJson(Object value) {
                try {
                    return mapper.writeValueAsString(value);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            }

            @Override
            public <T> T fromJson(String json, Class<T> targetType) {
                try {
                    return mapper.readValue(json, targetType);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            }
        };
    }
}
