package io.github.atengk.job.plugin.wakeup.redis;

import java.util.Collection;
import java.util.concurrent.CompletionStage;

/**
 * Redis 无状态 Pub/Sub 底层异步传输抽象接缝。
 *
 * <p>默认实现为基于 MIT 协议 Lettuce 的 {@link LettuceRedisWakeupTransport}；
 * 抽象为轻量接口以解耦状态机与网络 I/O，便于离线确定性单元测试。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public interface RedisWakeupTransport extends AutoCloseable {

    /**
     * 传输层异步事件回调监听器（允许在 Netty I/O 线程上触发，实现方禁止在回调内阻塞）。
     */
    interface Listener {

        /**
         * 收到远端 Redis 频道推送的唤醒信号。
         *
         * @param channel Redis 完整频道名
         * @param payload 无状态唤醒载荷（通常为发射节点随机实例标识）
         */
        void onMessage(String channel, String payload);

        /**
         * 底层订阅连接重连恢复时触发，供上层重新同步活跃频道并执行本地补偿唤醒。
         */
        void onConnected();

        /**
         * 底层订阅连接断开或遭遇异常时触发，供上层切换降级状态并触发限频告警。
         *
         * @param cause 断连根因，可能为 {@code null}
         */
        void onDisconnected(Throwable cause);
    }

    /**
     * 建立或重建底层发布与订阅连接。
     *
     * @param listener 异步消息与连接生命周期回调
     * @throws Exception 建连、认证或拓扑发现失败时抛出，由上层协调器捕获取消传播并退避重试
     */
    void connect(Listener listener) throws Exception;

    /**
     * 以完全非阻塞异步方式向指定频道发布无状态唤醒信号。
     *
     * @param channel 完整频道名
     * @param payload 极简信号载荷
     * @param sharded 为 {@code true} 时使用 Redis 7+ 分片发布 {@code SPUBLISH}，否则使用标准 {@code PUBLISH}
     * @return 异步完成凭证，失败时以异常态完成而不阻塞调用线程
     */
    CompletionStage<Void> publishAsync(String channel, String payload, boolean sharded);

    /**
     * 以非阻塞异步方式订阅指定频道集合。
     *
     * @param channels 待订阅频道集合
     * @param sharded  为 {@code true} 时使用 Redis 7+ 分片订阅 {@code SSUBSCRIBE}，否则使用标准 {@code SUBSCRIBE}
     * @return 异步完成凭证
     */
    CompletionStage<Void> subscribeAsync(Collection<String> channels, boolean sharded);

    /**
     * 以非阻塞异步方式退订指定频道集合。
     *
     * @param channels 待退订频道集合
     * @param sharded  为 {@code true} 时使用 Redis 7+ 分片退订 {@code SUNSUBSCRIBE}，否则使用标准 {@code UNSUBSCRIBE}
     * @return 异步完成凭证
     */
    CompletionStage<Void> unsubscribeAsync(Collection<String> channels, boolean sharded);

    /**
     * 判断当前底层传输连接是否处于可用状态。
     */
    boolean isConnected();

    /**
     * 幂等关闭底层连接与自有客户端资源（绝不关闭外部共享的宿主 {@code ClientResources}）。
     */
    @Override
    void close();
}
