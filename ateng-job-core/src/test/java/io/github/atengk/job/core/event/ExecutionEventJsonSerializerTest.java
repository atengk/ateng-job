package io.github.atengk.job.core.event;

import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ExecutionEventJsonSerializer} 单元测试：验证全部 13 个规范字段、RFC 8259 转义、空值处理及往返反序列化一致性。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class ExecutionEventJsonSerializerTest {

    private final DefaultJobJsonCodec codec = new DefaultJobJsonCodec();

    @Test
    void serializesAllFieldsAndRoundTripsThroughDefaultJobJsonCodec() {
        ExecutionEvent event = new ExecutionEvent(
                ExecutionEventType.ALERT_TRIGGERED,
                "exec-001",
                "tenant-a",
                "order-sync",
                "billing-group",
                "orderSyncHandler",
                3,
                1735459200123L,
                "连续失败 \"3\" 次\n换行\\反斜杠\t制表\u0001控制符",
                "IO_TIMEOUT",
                "下游超时",
                3,
                7
        );

        String json = ExecutionEventJsonSerializer.toJson(event);
        byte[] utf8 = ExecutionEventJsonSerializer.toUtf8Bytes(event);

        assertThat(new String(utf8, StandardCharsets.UTF_8)).isEqualTo(json);
        assertThat(json).contains("\"type\":\"ALERT_TRIGGERED\"")
                .contains("\"executionId\":\"exec-001\"")
                .contains("\"consecutiveFailures\":3")
                .contains("\"suppressedAlertCount\":7")
                .contains("\\u0001");

        ExecutionEvent decoded = codec.fromJson(json, ExecutionEvent.class);
        assertThat(decoded).isEqualTo(event);
    }

    @Test
    void serializesNullableFieldsAsJsonNull() {
        ExecutionEvent event = new ExecutionEvent(
                ExecutionEventType.EXECUTION_SUCCEEDED,
                "exec-002",
                "default",
                "report-daily",
                "default",
                "reportHandler",
                1,
                1735459200999L,
                null,
                null,
                null
        );

        String json = ExecutionEventJsonSerializer.toJson(event);
        assertThat(json).contains("\"summary\":null")
                .contains("\"errorCode\":null")
                .contains("\"errorMessage\":null")
                .contains("\"consecutiveFailures\":0")
                .contains("\"suppressedAlertCount\":0");

        ExecutionEvent decoded = codec.fromJson(json, ExecutionEvent.class);
        assertThat(decoded).isEqualTo(event);
    }

    @Test
    void rejectsNullEvent() {
        assertThatThrownBy(() -> ExecutionEventJsonSerializer.toJson(null))
                .isInstanceOf(NullPointerException.class);
    }
}
