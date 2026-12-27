package io.github.atengk.job.core.spi;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link DefaultJobJsonCodec} 纯 Java 零依赖 JSON 编解码往返测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class DefaultJobJsonCodecTest {

    private final JobJsonCodec codec = new DefaultJobJsonCodec();

    record NestedMeta(String env, boolean dryRun) {
    }

    record SampleParams(String target, int count, long timestamp, double ratio, boolean enabled,
                        List<String> tags, NestedMeta meta) {
    }

    @Test
    void roundTripsNullAndVoidSafely() {
        assertThat(codec.toJson(null)).isEqualTo("null");
        assertThat(codec.fromJson(null, Void.class)).isNull();
        assertThat(codec.fromJson("   ", Void.class)).isNull();
        assertThat(codec.fromJson("null", Void.class)).isNull();
        assertThat(codec.fromJson("null", SampleParams.class)).isNull();
    }

    @Test
    void roundTripsStringWithEscapesAndUnicode() {
        String original = "你好 \"ateng-job\"\nline2\t\\path";
        String json = codec.toJson(original);
        assertThat(codec.fromJson(json, String.class)).isEqualTo(original);
    }

    @Test
    void roundTripsPrimitives() {
        assertThat(codec.fromJson(codec.toJson(42), Integer.class)).isEqualTo(42);
        assertThat(codec.fromJson(codec.toJson(9_876_543_210L), Long.class)).isEqualTo(9_876_543_210L);
        assertThat(codec.fromJson(codec.toJson(3.25d), Double.class)).isEqualTo(3.25d);
        assertThat(codec.fromJson(codec.toJson(true), Boolean.class)).isTrue();
        assertThat(codec.fromJson(codec.toJson(false), Boolean.class)).isFalse();
    }

    @Test
    void roundTripsMapAndList() {
        Map<String, Object> source = Map.of(
                "name", "daily-report",
                "retries", 3,
                "active", true,
                "items", List.of("a", "b", 12)
        );
        String json = codec.toJson(source);
        @SuppressWarnings("unchecked")
        Map<String, Object> decoded = codec.fromJson(json, Map.class);

        assertThat(decoded.get("name")).isEqualTo("daily-report");
        assertThat(((Number) decoded.get("retries")).intValue()).isEqualTo(3);
        assertThat(decoded.get("active")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Object> items = (List<Object>) decoded.get("items");
        assertThat(items).containsExactly("a", "b", 12L);
    }

    @Test
    void roundTripsJavaRecordWithNestedRecordAndList() {
        SampleParams original = new SampleParams(
                "order-service",
                5,
                1798338600123L,
                0.75d,
                true,
                List.of("alpha", "beta"),
                new NestedMeta("prod", false)
        );

        String json = codec.toJson(original);
        SampleParams decoded = codec.fromJson(json, SampleParams.class);

        assertThat(decoded).isEqualTo(original);
    }

    @Test
    void rejectsMalformedJson() {
        assertThatThrownBy(() -> codec.fromJson("{invalid", SampleParams.class))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNonFiniteNumbersAndLossyIntegerConversion() {
        assertThatThrownBy(() -> codec.toJson(Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.toJson(Double.POSITIVE_INFINITY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.fromJson("1.5", Integer.class))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.fromJson("2.75", Long.class))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
