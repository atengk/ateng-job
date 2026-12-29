package io.github.atengk.job.plugin.event.kafka;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link KafkaEventConfig} 单元测试：验证配置校验、Kafka 3.9 幂等/超时协调（经真实 {@link ProducerConfig} 验真）、
 * 敏感项脱敏与非法 Topic/控制字符拦截。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class KafkaEventConfigTest {

    @Test
    void buildsProducerPropertiesAndMasksSecretsInToString() {
        KafkaEventConfig config = KafkaEventConfig.builder("127.0.0.1:9092,127.0.0.2:9092")
                .topic("ateng.job.audit-events")
                .partitionKeyStrategy(KafkaPartitionKeyStrategy.EXECUTION_ID)
                .acks("all")
                .compressionType("gzip")
                .sendTimeout(Duration.ofSeconds(4))
                .maxBlockMs(2500L)
                .producerProperty("security.protocol", "SASL_SSL")
                .producerProperty("sasl.jaas.config", "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"u\" password=\"TOP_SECRET_PASS\";")
                .producerProperty("ssl.keystore.password", "KEYSTORE_SECRET")
                .producerProperty("basic.auth.user.info", "USER:SECRET_INFO")
                .build();

        Properties props = config.toKafkaProducerProperties();
        assertThat(props.getProperty(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG)).isEqualTo("127.0.0.1:9092,127.0.0.2:9092");
        assertThat(props.getProperty(ProducerConfig.ACKS_CONFIG)).isEqualTo("all");
        assertThat(props.getProperty(ProducerConfig.COMPRESSION_TYPE_CONFIG)).isEqualTo("gzip");
        assertThat(props.getProperty(ProducerConfig.MAX_BLOCK_MS_CONFIG)).isEqualTo("2500");
        assertThat(props.getProperty(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG)).isEqualTo(StringSerializer.class.getName());
        assertThat(props.getProperty(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG)).isEqualTo(StringSerializer.class.getName());
        assertThat(props.getProperty(ProducerConfig.RETRIES_CONFIG)).isEqualTo("0");
        assertThat(props.getProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)).isEqualTo("false");

        String text = config.toString();
        assertThat(text).contains("security.protocol=SASL_SSL")
                .contains("sasl.jaas.config=***")
                .contains("ssl.keystore.password=***")
                .contains("basic.auth.user.info=***")
                .doesNotContain("TOP_SECRET_PASS")
                .doesNotContain("KEYSTORE_SECRET")
                .doesNotContain("SECRET_INFO");
    }

    @Test
    void reconcilesKafka3IdempotenceRetriesAndTimeoutCombinationsWithoutConfigException() {
        // 组合 1：宿主复用带来 retries=3，默认 acks=1 -> 自动关闭 enable.idempotence 防止 kafka-clients 3.9 抛 ConfigException
        KafkaEventConfig hostRetriesWithAcks1 = KafkaEventConfig.builder("127.0.0.1:9092")
                .acks("1")
                .producerProperty(ProducerConfig.RETRIES_CONFIG, "3")
                .build();
        assertThatCode(() -> new ProducerConfig(hostRetriesWithAcks1.toKafkaProducerProperties()))
                .doesNotThrowAnyException();

        // 组合 2：宿主开启 enable.idempotence=true 但默认 acks=1 -> 自动降级关闭幂等防启动崩溃
        KafkaEventConfig hostIdempotentWithAcks1 = KafkaEventConfig.builder("127.0.0.1:9092")
                .acks("1")
                .producerProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true")
                .build();
        Properties p2 = hostIdempotentWithAcks1.toKafkaProducerProperties();
        assertThat(p2.getProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)).isEqualTo("false");
        assertThatCode(() -> new ProducerConfig(p2)).doesNotThrowAnyException();

        // 组合 3：用户显式 acks=all + enable.idempotence=true 且未配 retries -> 保持有效 retries 满足幂等约束
        KafkaEventConfig fullIdempotent = KafkaEventConfig.builder("127.0.0.1:9092")
                .acks("all")
                .producerProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true")
                .build();
        Properties p3 = fullIdempotent.toKafkaProducerProperties();
        assertThat(p3.getProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)).isEqualTo("true");
        assertThatCode(() -> new ProducerConfig(p3)).doesNotThrowAnyException();

        // 组合 4：宿主配了较小的 delivery.timeout.ms 与较大的 linger.ms -> 安全协调避免 ConfigException 与 int 溢出
        KafkaEventConfig tightDelivery = KafkaEventConfig.builder("127.0.0.1:9092")
                .sendTimeout(Duration.ofSeconds(10))
                .producerProperty(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "2000")
                .producerProperty(ProducerConfig.LINGER_MS_CONFIG, "500")
                .build();
        Properties p4 = tightDelivery.toKafkaProducerProperties();
        assertThat(p4.getProperty(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG)).isEqualTo("1500");
        assertThatCode(() -> new ProducerConfig(p4)).doesNotThrowAnyException();

        // 组合 5：超大 linger.ms 不发生 int 溢出
        KafkaEventConfig hugeLinger = KafkaEventConfig.builder("127.0.0.1:9092")
                .producerProperty(ProducerConfig.LINGER_MS_CONFIG, String.valueOf(Integer.MAX_VALUE))
                .build();
        Properties p5 = hugeLinger.toKafkaProducerProperties();
        assertThat(Integer.parseInt(p5.getProperty(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG))).isPositive();
    }

    @Test
    void rejectsInvalidBootstrapTopicAcksCompressionAndControlChars() {
        assertThatThrownBy(() -> KafkaEventConfig.builder(" ").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaEventConfig.builder("127.0.0.1:9092\n").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaEventConfig.builder("127.0.0.1:9092").topic("..").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaEventConfig.builder("127.0.0.1:9092").topic("bad topic!").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaEventConfig.builder("127.0.0.1:9092").acks("2").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaEventConfig.builder("127.0.0.1:9092").compressionType("brotli").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaEventConfig.builder("127.0.0.1:9092").maxBlockMs(50L).build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
