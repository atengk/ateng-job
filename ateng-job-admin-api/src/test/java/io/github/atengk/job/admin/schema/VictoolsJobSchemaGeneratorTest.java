package io.github.atengk.job.admin.schema;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Set;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link VictoolsJobSchemaGenerator} Draft 2020-12 推导能力单元测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class VictoolsJobSchemaGeneratorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final VictoolsJobSchemaGenerator generator = new VictoolsJobSchemaGenerator(objectMapper);

    record OrderItem(
            @NotBlank
            @Size(min = 2, max = 32)
            @Pattern(regexp = "^SKU-[0-9]+$")
            @JsonProperty("sku_code")
            @JsonPropertyDescription("商品 SKU 编码")
            String skuCode,
            @Min(1)
            @Max(999)
            int quantity
    ) {
    }

    record BatchRequest<T>(
            @NotNull
            @Email
            @JsonPropertyDescription("结果通知邮箱")
            String notifyEmail,
            @NotNull
            @Size(min = 1, max = 50)
            List<T> items,
            @JsonIgnore
            String internalToken
    ) {
    }

    static class Holder {
        BatchRequest<OrderItem> payload;
    }

    @Test
    void returnsNullForVoidTypes() {
        assertThat(generator.generateSchema((Class<?>) null)).isNull();
        assertThat(generator.generateSchema(Void.class)).isNull();
        assertThat(generator.generateSchema(void.class)).isNull();
    }

    @Test
    void generatesDraft202012SchemaWithJacksonAndJakartaValidationConstraints() throws Exception {
        Type genericType = Holder.class.getDeclaredField("payload").getGenericType();
        String schemaJson = generator.generateSchema(genericType);
        JsonNode root = objectMapper.readTree(schemaJson);

        assertThat(root.path("$schema").asText()).isEqualTo("https://json-schema.org/draft/2020-12/schema");
        assertThat(root.path("type").asText()).isEqualTo("object");

        Set<String> rootRequired = StreamSupport.stream(root.path("required").spliterator(), false)
                .map(JsonNode::asText)
                .collect(java.util.stream.Collectors.toSet());
        assertThat(rootRequired).contains("notifyEmail", "items");

        JsonNode props = root.path("properties");
        assertThat(props.has("internalToken")).isFalse();
        assertThat(props.path("notifyEmail").path("description").asText()).isEqualTo("结果通知邮箱");
        assertThat(props.path("notifyEmail").path("type").asText()).isEqualTo("string");
        assertThat(props.path("notifyEmail").path("format").asText()).isEqualTo("email");
        assertThat(props.path("items").path("type").asText()).isEqualTo("array");
        assertThat(props.path("items").path("minItems").asInt()).isEqualTo(1);
        assertThat(props.path("items").path("maxItems").asInt()).isEqualTo(50);

        JsonNode itemNode = props.path("items").path("items");
        assertThat(itemNode.path("type").asText()).isEqualTo("object");
        Set<String> itemRequired = StreamSupport.stream(itemNode.path("required").spliterator(), false)
                .map(JsonNode::asText)
                .collect(java.util.stream.Collectors.toSet());
        assertThat(itemRequired).contains("sku_code");
        JsonNode skuNode = itemNode.path("properties").path("sku_code");
        assertThat(skuNode.path("description").asText()).isEqualTo("商品 SKU 编码");
        assertThat(skuNode.path("minLength").asInt()).isEqualTo(2);
        assertThat(skuNode.path("maxLength").asInt()).isEqualTo(32);
        assertThat(skuNode.path("pattern").asText()).isEqualTo("^SKU-[0-9]+$");

        JsonNode qtyNode = itemNode.path("properties").path("quantity");
        assertThat(qtyNode.path("minimum").asInt()).isEqualTo(1);
        assertThat(qtyNode.path("maximum").asInt()).isEqualTo(999);
    }

    @Test
    void generatesSchemaForRecordClassAndCachesResult() {
        String first = generator.generateSchema(OrderItem.class);
        String second = generator.generateSchema(OrderItem.class);
        assertThat(first).isSameAs(second).contains("sku_code").contains("quantity");
    }
}
