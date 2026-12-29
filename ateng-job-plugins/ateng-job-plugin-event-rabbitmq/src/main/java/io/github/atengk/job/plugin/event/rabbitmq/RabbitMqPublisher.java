package io.github.atengk.job.plugin.event.rabbitmq;

import com.rabbitmq.client.AMQP;

/**
 * RabbitMQ 旁路事件底层发布传输接缝。
 *
 * <p>默认由 {@link AmqpRabbitMqPublisher} 基于官方 {@code com.rabbitmq:amqp-client} 实现懒建连、
 * 自动重连与 Publisher Confirm；测试场景可直接注入轻量内存实现以验证协议封装、退避重试与故障隔离。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public interface RabbitMqPublisher extends AutoCloseable {

    /**
     * 向指定 Exchange 与 Routing Key 发布单条 AMQP 消息。
     *
     * @param exchange   目标交换机名称（允许空字符串指向默认交换机）
     * @param routingKey 渲染后的路由键
     * @param properties AMQP 消息头与持久化等元数据属性
     * @param body       UTF-8 编码的事件 JSON 载荷字节数组
     * @throws Exception 发生网络中断、Broker 拒收或协议错误时抛出
     */
    void publish(String exchange,
                 String routingKey,
                 AMQP.BasicProperties properties,
                 byte[] body) throws Exception;

    @Override
    void close();
}
