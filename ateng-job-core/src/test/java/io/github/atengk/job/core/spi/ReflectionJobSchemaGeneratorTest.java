package io.github.atengk.job.core.spi;

import org.junit.jupiter.api.Test;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 纯 JDK 17 反射兜底 {@link ReflectionJobSchemaGenerator} 单元测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class ReflectionJobSchemaGeneratorTest {

    enum Priority {
        HIGH, NORMAL, LOW
    }

    record Address(String city, LocalDate since) {
    }

    record OrderPayload(
            String orderNo,
            int quantity,
            BigDecimal amount,
            boolean urgent,
            Priority priority,
            Instant expireAt,
            URI callbackUrl,
            Address address,
            List<String> tags,
            Map<String, Integer> counters
    ) {
    }

    record Envelope<T>(String batchId, List<T> items) {
    }

    static final class Node {
        String id;
        Node next;
    }

    static class GenericHolder {
        Envelope<Address> field;
        Envelope<Envelope<String>> nestedSameRawType;
    }

    static class BaseDto {
        public static String IGNORED_STATIC = "x";
        private transient String ignoredTransient;
        private String inheritedId;
    }

    static class ChildDto extends BaseDto {
        private int score;
    }

    private final JobSchemaGenerator generator = JobSchemaGenerator.reflectionFallback();

    @Test
    void returnsNullForVoidTypes() {
        assertThat(generator.generateSchema((Class<?>) null)).isNull();
        assertThat(generator.generateSchema(Void.class)).isNull();
        assertThat(generator.generateSchema(void.class)).isNull();
    }

    @Test
    void generatesDraft202012SchemaForNestedRecordAndScalars() {
        String json = generator.generateSchema(OrderPayload.class);
        assertThat(json)
                .contains("\"$schema\":\"https://json-schema.org/draft/2020-12/schema\"")
                .contains("\"orderNo\":{\"type\":\"string\"}")
                .contains("\"quantity\":{\"type\":\"integer\"}")
                .contains("\"amount\":{\"type\":\"number\"}")
                .contains("\"urgent\":{\"type\":\"boolean\"}")
                .contains("\"enum\":[\"HIGH\",\"NORMAL\",\"LOW\"]")
                .contains("\"format\":\"date-time\"")
                .contains("\"format\":\"date\"")
                .contains("\"format\":\"uri\"")
                .contains("\"address\":{\"type\":\"object\",\"properties\":")
                .contains("\"tags\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}")
                .contains("\"counters\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"integer\"}}");
    }

    @Test
    void resolvesParameterizedGenericRecordType() throws NoSuchFieldException {
        Type genericType = GenericHolder.class.getDeclaredField("field").getGenericType();
        assertThat(genericType).isInstanceOf(ParameterizedType.class);

        String json = generator.generateSchema(genericType);
        assertThat(json)
                .contains("\"$schema\":\"https://json-schema.org/draft/2020-12/schema\"")
                .contains("\"batchId\":{\"type\":\"string\"}")
                .contains("\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}")
                .contains("\"format\":\"date\"");
    }

    @Test
    void guardsSelfReferencingCyclesWithoutStackOverflow() {
        String json = generator.generateSchema(Node.class);
        assertThat(json)
                .contains("\"id\":{\"type\":\"string\"}")
                .contains("\"next\":{\"type\":\"object\"}");
    }

    @Test
    void resolvesNestedSameRawGenericTypeAndSkipsStaticOrTransientFields() throws NoSuchFieldException {
        Type nestedType = GenericHolder.class.getDeclaredField("nestedSameRawType").getGenericType();
        String nestedJson = generator.generateSchema(nestedType);
        assertThat(nestedJson)
                .contains("\"batchId\":{\"type\":\"string\"}")
                .contains("\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"batchId\":{\"type\":\"string\"}")
                .contains("\"items\":{\"type\":\"string\"}");

        String pojoJson = generator.generateSchema(ChildDto.class);
        assertThat(pojoJson)
                .contains("\"score\":{\"type\":\"integer\"}")
                .contains("\"inheritedId\":{\"type\":\"string\"}")
                .doesNotContain("IGNORED_STATIC")
                .doesNotContain("ignoredTransient");
    }
}
