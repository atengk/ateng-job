package io.github.atengk.job.plugin.event.rocketmq;

import java.util.Map;

/**
 * RocketMQ 5.x 旁路事件底层发布传输接缝。
 *
 * <p>默认由 {@link DefaultRocketMqPublisher} 基于官方 Shaded {@code rocketmq-client-java}
 * 实现 5.x Proxy gRPC 懒建连与有界异步发送；测试场景可注入无网络轻量实现验证协议映射、
 * 退避重试与故障隔离。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public interface RocketMqPublisher extends AutoCloseable {

    /**
     * 向指定 RocketMQ 5.x Topic 发布单条普通事件消息。
     *
     * @param topic      目标 Topic 名称
     * @param tag        映射后的消息 Tag
     * @param key        消息 Key（默认绑定 {@code executionId}，可为空）
     * @param properties 标准化消息属性（事件类型、租户、工作组、定义键与执行 ID）
     * @param body       UTF-8 编码的事件 JSON 载荷字节数组
     * @throws Exception 发生网络故障、Proxy 超时或协议拒收时抛出
     */
    void publish(String topic,
                 String tag,
                 String key,
                 Map<String, String> properties,
                 byte[] body) throws Exception;

    @Override
    void close();
}
