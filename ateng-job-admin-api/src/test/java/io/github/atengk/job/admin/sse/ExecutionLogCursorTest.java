package io.github.atengk.job.admin.sse;

import io.github.atengk.job.admin.exception.AdminBadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ExecutionLogCursor} {@code Last-Event-ID}（{@code <attempt>:<seq>}）解析与格式化单元测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
class ExecutionLogCursorTest {

    @Test
    void returnsInitialCursorWhenHeaderIsAbsentOrBlank() {
        assertThat(ExecutionLogCursor.parse(null)).isEqualTo(ExecutionLogCursor.INITIAL);
        assertThat(ExecutionLogCursor.parse("")).isEqualTo(ExecutionLogCursor.INITIAL);
        assertThat(ExecutionLogCursor.parse("   \t  ")).isEqualTo(ExecutionLogCursor.INITIAL);
        assertThat(ExecutionLogCursor.INITIAL.attempt()).isEqualTo(1);
        assertThat(ExecutionLogCursor.INITIAL.seq()).isEqualTo(0L);
    }

    @Test
    void parsesValidCursorsAndFormatsBackToAttemptColonSeq() {
        ExecutionLogCursor parsed = ExecutionLogCursor.parse("1:42");
        assertThat(parsed.attempt()).isEqualTo(1);
        assertThat(parsed.seq()).isEqualTo(42L);
        assertThat(parsed.format()).isEqualTo("1:42");

        ExecutionLogCursor trimmed = ExecutionLogCursor.parse("  2:0  ");
        assertThat(trimmed.attempt()).isEqualTo(2);
        assertThat(trimmed.seq()).isEqualTo(0L);
        assertThat(ExecutionLogCursor.format(3, 128L)).isEqualTo("3:128");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0:1",
            "-1:0",
            "1:-1",
            "+1:2",
            "1:+2",
            "01:2",
            "1:02",
            "abc",
            "1:",
            ":5",
            "1:2:3",
            "2 : 0",
            "999999999999:1",
            "1:999999999999999999999"
    })
    void rejectsInvalidLastEventIdWithSpecificErrorCode(String invalid) {
        assertThatThrownBy(() -> ExecutionLogCursor.parse(invalid))
                .isInstanceOf(AdminBadRequestException.class)
                .satisfies(ex -> assertThat(((AdminBadRequestException) ex).code())
                        .isEqualTo("INVALID_LAST_EVENT_ID"));
    }
}
