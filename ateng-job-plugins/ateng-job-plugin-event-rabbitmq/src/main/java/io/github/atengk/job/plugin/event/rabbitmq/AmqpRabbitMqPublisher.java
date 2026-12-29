package io.github.atengk.job.plugin.event.rabbitmq;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Method;
import com.rabbitmq.client.PossibleAuthenticationFailureException;
import com.rabbitmq.client.ShutdownSignalException;
import io.github.atengk.job.core.event.NonRetryableEventDeliveryException;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于官方 {@code com.rabbitmq:amqp-client} 的默认 {@link RabbitMqPublisher} 实现（零 {@code synchronized}）。
 *
 * <p>采用后台首次投递时懒建连 + 失败自动重建策略，确保 RabbitMQ 临时不可用时绝不阻断宿主应用启动；
 * 所有通道操作经 {@link ReentrantLock#lockInterruptibly()} 串行化，兼顾多派发线程安全、JDK 21/25 虚拟线程
 * 零 Carrier Pinning 与优雅停机即时中断退出。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class AmqpRabbitMqPublisher implements RabbitMqPublisher {

    private static final int CLOSE_TIMEOUT_MS = 2_000;
    private static final int MAX_CAUSE_DEPTH = 8;

    /**
     * 确定性配置、权限或消息超限类 AMQP 0-9-1 响应码（继续重试无意义，需立即快速失败；
     * 资源临时告警 506 RESOURCE_ERROR 保留可重试语义）。
     */
    private static final Set<Integer> NON_RETRYABLE_AMQP_REPLY_CODES = Set.of(
            AMQP.CONTENT_TOO_LARGE,    // 311 单条消息体积超限
            AMQP.ACCESS_REFUSED,       // 403 越权访问 vhost/exchange
            AMQP.NOT_FOUND,            // 404 目标 exchange 不存在（declareExchange=false 时）
            AMQP.PRECONDITION_FAILED,  // 406 已有 exchange 类型或属性不匹配
            AMQP.COMMAND_INVALID,      // 503 协议指令不合法
            AMQP.CHANNEL_ERROR,        // 504 通道协议错
            AMQP.UNEXPECTED_FRAME,     // 505 非法帧
            AMQP.NOT_ALLOWED,          // 530 操作不被允许
            AMQP.NOT_IMPLEMENTED       // 540 服务端未实现能力
    );

    private final RabbitMqEventConfig config;
    private final ConnectionFactory connectionFactory;
    private final ReentrantLock channelLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile Connection activeConnection;
    private volatile Channel activeChannel;

    AmqpRabbitMqPublisher(RabbitMqEventConfig config, ConnectionFactory connectionFactory) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory 不能为空");
    }

    @Override
    public void publish(String exchange,
                        String routingKey,
                        AMQP.BasicProperties properties,
                        byte[] body) throws Exception {
        channelLock.lockInterruptibly();
        try {
            if (closed.get()) {
                throw new NonRetryableEventDeliveryException("RabbitMQ 事件发布通道已关闭");
            }
            Channel channel = ensureChannelLocked();
            channel.basicPublish(exchange, routingKey, false, properties, body);
            if (config.publisherConfirms()) {
                long confirmTimeoutMs = Math.max(1L, config.publishConfirmTimeout().toMillis());
                channel.waitForConfirmsOrDie(confirmTimeoutMs);
            }
        } catch (InterruptedException ex) {
            throw ex;
        } catch (NonRetryableEventDeliveryException ex) {
            resetConnectionLocked();
            throw ex;
        } catch (PossibleAuthenticationFailureException ex) {
            resetConnectionLocked();
            throw new NonRetryableEventDeliveryException(
                    "RabbitMQ 认证失败 [endpoint=" + config.maskedEndpoint() + "]: " + ex.getMessage(), ex);
        } catch (IOException | TimeoutException | ShutdownSignalException ex) {
            resetConnectionLocked();
            Integer replyCode = extractAmqpReplyCode(ex);
            if (replyCode != null && NON_RETRYABLE_AMQP_REPLY_CODES.contains(replyCode)) {
                throw new NonRetryableEventDeliveryException(
                        "RabbitMQ 返回不可重试协议错误 [replyCode=" + replyCode + ", exchange=" + exchange
                                + ", endpoint=" + config.maskedEndpoint() + "]: " + ex.getMessage(), ex);
            }
            throw new IOException(
                    "RabbitMQ 消息投递失败 [exchange=" + exchange + ", routingKey=" + routingKey
                            + ", endpoint=" + config.maskedEndpoint() + "]: " + ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            resetConnectionLocked();
            throw new NonRetryableEventDeliveryException(
                    "RabbitMQ 发布参数不合法 [exchange=" + exchange + "]: " + ex.getMessage(), ex);
        } finally {
            channelLock.unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 先尝试中止在途连接，防止慢速建连或确认阻塞持锁拖死优雅停机
        abortQuietly(activeConnection);
        boolean locked = false;
        try {
            locked = channelLock.tryLock(500L, TimeUnit.MILLISECONDS);
            if (locked) {
                resetConnectionLocked();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                channelLock.unlock();
            }
        }
    }

    private Channel ensureChannelLocked() throws IOException, TimeoutException, NonRetryableEventDeliveryException {
        Channel currentChannel = activeChannel;
        Connection currentConnection = activeConnection;
        if (currentConnection != null && currentConnection.isOpen()
                && currentChannel != null && currentChannel.isOpen()) {
            return currentChannel;
        }

        resetConnectionLocked();
        Connection newConnection = connectionFactory.newConnection("ateng-job-event-rabbitmq");
        // 先发布连接引用再二次复查关停标志，消除与 close() 并发时的连接泄漏窗口
        activeConnection = newConnection;
        if (closed.get()) {
            resetConnectionLocked();
            throw new NonRetryableEventDeliveryException("RabbitMQ 事件发布通道已关闭");
        }

        Channel newChannel = newConnection.createChannel();
        activeChannel = newChannel;

        if (config.declareExchange() && !config.exchange().isEmpty()) {
            newChannel.exchangeDeclare(config.exchange(), config.exchangeType(), true);
        }
        if (config.publisherConfirms()) {
            newChannel.confirmSelect();
        }
        return newChannel;
    }

    private void resetConnectionLocked() {
        Channel ch = activeChannel;
        Connection conn = activeConnection;
        activeChannel = null;
        activeConnection = null;
        closeChannelQuietly(ch);
        closeConnectionQuietly(conn);
    }

    private static void closeChannelQuietly(Channel channel) {
        if (channel == null) {
            return;
        }
        try {
            if (channel.isOpen()) {
                channel.close();
            }
        } catch (Exception ignored) {
            // 清理已损坏通道时静默兜底
        }
    }

    private static void closeConnectionQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            if (connection.isOpen()) {
                connection.close(CLOSE_TIMEOUT_MS);
            }
        } catch (Exception ignored) {
            abortQuietly(connection);
        }
    }

    private static void abortQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.abort(CLOSE_TIMEOUT_MS);
        } catch (Exception ignored) {
            // 停机中止兜底忽略
        }
    }

    static Integer extractAmqpReplyCode(Throwable throwable) {
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth < MAX_CAUSE_DEPTH) {
            if (cursor instanceof ShutdownSignalException signal) {
                Method reason = signal.getReason();
                if (reason instanceof AMQP.Channel.Close channelClose) {
                    return channelClose.getReplyCode();
                }
                if (reason instanceof AMQP.Connection.Close connClose) {
                    return connClose.getReplyCode();
                }
            }
            cursor = cursor.getCause();
            depth++;
        }
        return null;
    }
}
