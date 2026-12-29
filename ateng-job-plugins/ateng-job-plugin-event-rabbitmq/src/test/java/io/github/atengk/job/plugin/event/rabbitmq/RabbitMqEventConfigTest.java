package io.github.atengk.job.plugin.event.rabbitmq;

import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RabbitMqEventConfig} 与 {@link RabbitMqRoutingKeyTemplate} 单元测试：
 * 覆盖默认值、连接属性/URI 解析、路由键模板渲染与 AMQP 段清洗、参数红线与凭据脱敏。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RabbitMqEventConfigTest {

    @Test
    void buildsWithSafeDefaultsAndMasksCredentialsInToString() {
        RabbitMqEventConfig config = RabbitMqEventConfig.builder()
                .host("10.0.0.21")
                .port(5672)
                .virtualHost("/ateng")
                .username("job-admin")
                .password("TOP_SECRET_RABBIT_PASS")
                .build();

        assertThat(config.host()).isEqualTo("10.0.0.21");
        assertThat(config.port()).isEqualTo(5672);
        assertThat(config.virtualHost()).isEqualTo("/ateng");
        assertThat(config.username()).isEqualTo("job-admin");
        assertThat(config.password()).isEqualTo("TOP_SECRET_RABBIT_PASS");
        assertThat(config.exchange()).isEqualTo(RabbitMqEventConfig.DEFAULT_EXCHANGE);
        assertThat(config.exchangeType()).isEqualTo(RabbitMqEventConfig.DEFAULT_EXCHANGE_TYPE);
        assertThat(config.declareExchange()).isTrue();
        assertThat(config.routingKeyTemplate().pattern()).isEqualTo(RabbitMqEventConfig.DEFAULT_ROUTING_KEY_TEMPLATE);
        assertThat(config.persistent()).isTrue();
        assertThat(config.publisherConfirms()).isTrue();
        assertThat(config.connectTimeout()).isEqualTo(RabbitMqEventConfig.DEFAULT_CONNECT_TIMEOUT);
        assertThat(config.publishConfirmTimeout()).isEqualTo(RabbitMqEventConfig.DEFAULT_PUBLISH_CONFIRM_TIMEOUT);

        String text = config.toString();
        assertThat(text).doesNotContain("TOP_SECRET_RABBIT_PASS");
        assertThat(text).contains("***");
    }

    @Test
    void masksEmbeddedCredentialsInsideAmqpUri() {
        RabbitMqEventConfig config = RabbitMqEventConfig.builder()
                .uri("amqps://prod-user:SUPER_SECRET_URI_PASS@mq.example.com:5671/orders")
                .build();

        assertThat(config.uri()).isEqualTo("amqps://prod-user:SUPER_SECRET_URI_PASS@mq.example.com:5671/orders");
        String text = config.toString();
        assertThat(text).doesNotContain("SUPER_SECRET_URI_PASS");
        assertThat(text).contains("amqps://***@mq.example.com:5671/orders");

        // 显式覆盖项在 uri != null 时仍应生效而不被静默丢弃
        RabbitMqEventConfig overridden = RabbitMqEventConfig.builder()
                .uri("amqp://uri-user:URI_PASS@mq.example.com:5672/uri-vhost")
                .username("override-user")
                .password("OVERRIDE_SECRET")
                .virtualHost("/override-vhost")
                .port(5679)
                .build();
        com.rabbitmq.client.ConnectionFactory cf = overridden.toConnectionFactory();
        assertThat(cf.getHost()).isEqualTo("mq.example.com");
        assertThat(cf.getPort()).isEqualTo(5679);
        assertThat(cf.getVirtualHost()).isEqualTo("/override-vhost");
        assertThat(cf.getUsername()).isEqualTo("override-user");
        assertThat(cf.getPassword()).isEqualTo("OVERRIDE_SECRET");
    }

    @Test
    void rendersRoutingKeyTemplateAndSanitizesAmqpTopicWildcardsAndLength() {
        RabbitMqRoutingKeyTemplate template = RabbitMqRoutingKeyTemplate.parse(
                "ateng.job.{tenantId}.{workerGroup}.{eventType}.{definitionKey}");
        ExecutionEvent event = new ExecutionEvent(
                ExecutionEventType.ALERT_TRIGGERED,
                "exec-1",
                "tenant.a*b#c",
                "order.sync/v1",
                "orders group",
                "orderSyncHandler",
                2,
                1_700_000_000_000L,
                null,
                "TIMEOUT",
                "下游超时",
                3,
                0
        );

        String routingKey = template.render(event);
        assertThat(routingKey).isEqualTo("ateng.job.tenant_a_b_c.orders_group.ALERT_TRIGGERED.order_sync/v1");

        // 超过 AMQP 0-9-1 255 UTF-8 字节上限时安全截断，杜绝协议层拒绝
        String longTenant = "t".repeat(300);
        ExecutionEvent oversized = new ExecutionEvent(
                ExecutionEventType.EXECUTION_SUCCEEDED,
                "exec-2",
                longTenant,
                "job-a",
                "default",
                "job-a",
                1,
                1_700_000_000_000L,
                "ok",
                null,
                null,
                0,
                0
        );
        String truncated = RabbitMqRoutingKeyTemplate.parse("ateng.job.{tenantId}.{eventType}").render(oversized);
        assertThat(truncated.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(255);
    }

    @Test
    void allowsEmptyDefaultExchangeAndRejectsInvalidParameters() {
        RabbitMqEventConfig defaultExchangeCfg = RabbitMqEventConfig.builder()
                .host("127.0.0.1")
                .exchange("")
                .declareExchange(false)
                .persistent(false)
                .publisherConfirms(false)
                .build();
        assertThat(defaultExchangeCfg.exchange()).isEmpty();
        assertThat(defaultExchangeCfg.declareExchange()).isFalse();
        assertThat(defaultExchangeCfg.persistent()).isFalse();
        assertThat(defaultExchangeCfg.publisherConfirms()).isFalse();

        // 未知占位符必须启动期 fail-fast
        assertThatThrownBy(() -> RabbitMqRoutingKeyTemplate.parse("ateng.{unknownVar}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持的路由键占位符");

        // 未闭合花括号必须拒绝
        assertThatThrownBy(() -> RabbitMqRoutingKeyTemplate.parse("ateng.{tenantId"))
                .isInstanceOf(IllegalArgumentException.class);

        // 非法交换机类型
        assertThatThrownBy(() -> RabbitMqEventConfig.builder().exchangeType("invalid").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exchangeType");

        // 非法端口与 URI 协议
        assertThatThrownBy(() -> RabbitMqEventConfig.builder().port(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RabbitMqEventConfig.builder().uri("http://127.0.0.1:5672").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("amqp://");

        // 控制字符与凭据注入、亚毫秒超时拦截（防止 waitForConfirms(0) 无限阻塞）
        assertThatThrownBy(() -> RabbitMqEventConfig.builder().host("127.0.0.1\r\n").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
        assertThatThrownBy(() -> RabbitMqEventConfig.builder().host("AMQPS://user:TOP_SECRET@mq.local").build())
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("TOP_SECRET"));
        assertThatThrownBy(() -> RabbitMqEventConfig.builder().connectTimeout(Duration.ZERO).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RabbitMqEventConfig.builder().publishConfirmTimeout(Duration.ofNanos(500_000)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1ms");
    }
}
