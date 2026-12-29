package io.github.atengk.job.plugin.event.rocketmq;

import io.github.atengk.job.core.model.ExecutionEventType;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RocketMqEventConfig} 单元测试：验证 5.x Proxy 地址规范、Topic/Tag 校验、
 * 静态会话凭据脱敏、ClientConfiguration 构建与失败快速拦截。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RocketMqEventConfigTest {

    @Test
    void buildsClientConfigurationWithDefaultsTagMappingAndMaskedCredentials() {
        RocketMqEventConfig config = RocketMqEventConfig.builder("10.0.1.11:8081;10.0.1.12:8081")
                .topic("ateng-job-prod-events")
                .namespace("orders-ns")
                .sslEnabled(true)
                .credentials("AK_TEST_001", "SK_TOP_SECRET_999")
                .tagPrefix("job_")
                .tagMapping(ExecutionEventType.ALERT_TRIGGERED, "critical_alert")
                .requestTimeout(Duration.ofSeconds(4))
                .sendTimeout(Duration.ofSeconds(6))
                .build();

        assertThat(config.endpoints()).isEqualTo("10.0.1.11:8081;10.0.1.12:8081");
        assertThat(config.topic()).isEqualTo("ateng-job-prod-events");
        assertThat(config.namespace()).isEqualTo("orders-ns");
        assertThat(config.sslEnabled()).isTrue();
        assertThat(config.resolveTag(ExecutionEventType.EXECUTION_SUCCEEDED)).isEqualTo("job_EXECUTION_SUCCEEDED");
        assertThat(config.resolveTag(ExecutionEventType.ALERT_TRIGGERED)).isEqualTo("critical_alert");

        ClientConfiguration clientConfig = config.toClientConfiguration();
        assertThat(clientConfig.getEndpoints()).isEqualTo("10.0.1.11:8081;10.0.1.12:8081");
        assertThat(clientConfig.getNamespace()).isEqualTo("orders-ns");
        assertThat(clientConfig.isSslEnabled()).isTrue();
        assertThat(clientConfig.getRequestTimeout()).isEqualTo(Duration.ofSeconds(4));
        assertThat(clientConfig.getMaxStartupAttempts()).isEqualTo(1);
        assertThat(clientConfig.getCredentialsProvider()).isPresent();

        String text = config.toString();
        assertThat(text).doesNotContain("AK_TEST_001");
        assertThat(text).doesNotContain("SK_TOP_SECRET_999");
        assertThat(text).contains("***");
    }

    @Test
    void rejectsInvalidEndpointsTopicsTagsPartialCredentialsAndControlChars() {
        // 空 Map 传入 tagMappings 与合法 IPv6 Proxy 地址必须安全放行
        RocketMqEventConfig emptyTagMapCfg = RocketMqEventConfig.builder("[::1]:8081")
                .tagMappings(java.util.Map.of())
                .build();
        assertThat(emptyTagMapCfg.tagMappings()).isEmpty();
        assertThat(emptyTagMapCfg.endpoints()).isEqualTo("[::1]:8081");

        // 禁止带协议前缀、缺少端口、末尾分号或误用逗号分隔多地址
        assertThatThrownBy(() -> RocketMqEventConfig.builder("http://127.0.0.1:8081").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("5.x Proxy");
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("端口");
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081;").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("空地址项");
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081,127.0.0.2:8081").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("分号");
        assertThatThrownBy(() -> RocketMqEventConfig.builder("   ").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081")
                .sendTimeout(Duration.ofNanos(100_000))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1ms");

        // RocketMQ Topic 禁止包含点号 '.'
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081")
                .topic("ateng.job.events")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("点号");

        // Tag 禁止 '||'、'*' 与空白
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081")
                .tagMapping(ExecutionEventType.EXECUTION_FAILED, "a||b")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("||");
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081")
                .tagPrefix("bad*")
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        // AccessKey / SecretKey 只配其一必须失败
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081")
                .credentials("AK_ONLY", null)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("同时配置");

        // 控制字符与非法超时
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081\n").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
        assertThatThrownBy(() -> RocketMqEventConfig.builder("127.0.0.1:8081")
                .sendTimeout(Duration.ZERO)
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
