package io.github.atengk.job.plugin.event.rocketmq;

import io.github.atengk.job.core.event.NonRetryableEventDeliveryException;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageBuilder;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.apache.rocketmq.client.java.exception.BadRequestException;
import org.apache.rocketmq.client.java.exception.ForbiddenException;
import org.apache.rocketmq.client.java.exception.PayloadEmptyException;
import org.apache.rocketmq.client.java.exception.PayloadTooLargeException;
import org.apache.rocketmq.client.java.exception.PaymentRequiredException;
import org.apache.rocketmq.client.java.exception.RequestHeaderFieldsTooLargeException;
import org.apache.rocketmq.client.java.exception.UnauthorizedException;
import org.apache.rocketmq.client.java.exception.UnsupportedException;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于 Apache RocketMQ 5.x 官方 Shaded {@code rocketmq-client-java} 的默认 {@link RocketMqPublisher} 实现
 * （零 {@code synchronized}，兼容 JDK 21/25 虚拟线程）。
 *
 * <p>延迟至后台派发线程首次投递时才向 RocketMQ 5.x Proxy 建连并拉取路由（{@code maxStartupAttempts=1}），
 * 确保下游 Proxy 临时不可用时宿主应用正常启动、主调度零受阻；单条消息经 {@link Producer#sendAsync(Message)}
 * 配合有界 {@code sendTimeout} 异步等待，支持优雅停机即时中断退出。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class DefaultRocketMqPublisher implements RocketMqPublisher {

    private static final int MAX_CAUSE_DEPTH = 8;

    private final RocketMqEventConfig config;
    private final ClientServiceProvider provider;
    private final ReentrantLock producerInitLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile Producer activeProducer;

    DefaultRocketMqPublisher(RocketMqEventConfig config) {
        this(config, ClientServiceProvider.loadService());
    }

    DefaultRocketMqPublisher(RocketMqEventConfig config, ClientServiceProvider provider) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.provider = Objects.requireNonNull(provider, "provider 不能为空");
    }

    @Override
    public void publish(String topic,
                        String tag,
                        String key,
                        Map<String, String> properties,
                        byte[] body) throws Exception {
        if (closed.get()) {
            throw new NonRetryableEventDeliveryException("RocketMQ 5.x 事件发布通道已关闭");
        }
        Producer producer = ensureProducer();

        MessageBuilder messageBuilder = provider.newMessageBuilder()
                .setTopic(topic)
                .setBody(body);
        if (tag != null && !tag.isBlank()) {
            messageBuilder.setTag(tag);
        }
        if (key != null && !key.isBlank()) {
            messageBuilder.setKeys(key);
        }
        if (properties != null) {
            for (Map.Entry<String, String> entry : properties.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    messageBuilder.addProperty(entry.getKey(), entry.getValue());
                }
            }
        }
        Message message;
        try {
            message = messageBuilder.build();
        } catch (RuntimeException ex) {
            throw new NonRetryableEventDeliveryException(
                    "构建 RocketMQ 5.x 消息对象失败 [topic=" + topic + ", tag=" + tag + "]: " + ex.getMessage(), ex);
        }

        CompletableFuture<SendReceipt> future;
        try {
            future = producer.sendAsync(message);
        } catch (RuntimeException ex) {
            if (isProducerUnusableState(ex)) {
                resetProducer(producer);
            }
            rethrowClassified(ex, topic);
            return;
        }
        try {
            future.get(Math.max(1L, config.sendTimeout().toMillis()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            future.cancel(true);
            throw ex;
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new IOException(
                    "RocketMQ 5.x 消息发送确认超时 [endpoints=" + config.endpoints()
                            + ", topic=" + topic + ", timeout=" + config.sendTimeout() + "]", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (isProducerUnusableState(cause)) {
                resetProducer(producer);
            }
            rethrowClassified(cause, topic);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Producer current = activeProducer;
        activeProducer = null;
        closeProducerQuietly(current);

        boolean locked = false;
        try {
            locked = producerInitLock.tryLock(500L, TimeUnit.MILLISECONDS);
            if (locked) {
                Producer residual = activeProducer;
                activeProducer = null;
                closeProducerQuietly(residual);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                producerInitLock.unlock();
            }
        }
    }

    private Producer ensureProducer() throws Exception {
        Producer existing = activeProducer;
        if (existing != null) {
            return existing;
        }
        producerInitLock.lockInterruptibly();
        try {
            if (closed.get()) {
                throw new NonRetryableEventDeliveryException("RocketMQ 5.x 事件发布通道已关闭");
            }
            if (activeProducer != null) {
                return activeProducer;
            }
            ClientConfiguration clientConfig = config.toClientConfiguration();
            Producer created;
            try {
                created = provider.newProducerBuilder()
                        .setClientConfiguration(clientConfig)
                        .setTopics(config.topic())
                        // 客户端内置重试收口为 1，由共享 AsyncExecutionEventSink 统一执行退避重试与指标统计
                        .setMaxAttempts(1)
                        .build();
            } catch (ClientException | RuntimeException ex) {
                rethrowClassified(ex, config.topic());
                throw ex;
            }
            if (closed.get()) {
                closeProducerQuietly(created);
                throw new NonRetryableEventDeliveryException("RocketMQ 5.x 事件发布通道已关闭");
            }
            activeProducer = created;
            return created;
        } finally {
            producerInitLock.unlock();
        }
    }

    private void rethrowClassified(Throwable cause, String topic) throws Exception {
        if (cause instanceof Error err) {
            throw err;
        }
        if (cause instanceof InterruptedException interrupted) {
            throw interrupted;
        }
        if (isNonRetryableCause(cause)) {
            throw new NonRetryableEventDeliveryException(
                    "RocketMQ 5.x 返回不可重试错误 [endpoints=" + config.endpoints()
                            + ", topic=" + topic + "]: " + cause.getMessage(), cause);
        }
        throw new IOException(
                "RocketMQ 5.x 投递失败 [endpoints=" + config.endpoints()
                        + ", topic=" + topic + "]: " + cause.getMessage(), cause);
    }

    static boolean isNonRetryableCause(Throwable cause) {
        Throwable cursor = cause;
        int depth = 0;
        while (cursor != null && depth < MAX_CAUSE_DEPTH) {
            // 注意：rocketmq-client-java 启动期遭遇网络/路由瞬时故障时，内部 Guava Service 会抛出外层 IllegalStateException，
            // 因此严禁将通用 IllegalStateException 误判为不可重试，必须沿因果链精确匹配确定性协议/鉴权异常。
            if (cursor instanceof BadRequestException
                    || cursor instanceof UnauthorizedException
                    || cursor instanceof ForbiddenException
                    || cursor instanceof PayloadTooLargeException
                    || cursor instanceof PayloadEmptyException
                    || cursor instanceof RequestHeaderFieldsTooLargeException
                    || cursor instanceof UnsupportedException
                    || cursor instanceof PaymentRequiredException
                    || cursor instanceof IllegalArgumentException) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private void resetProducer(Producer broken) {
        if (broken == null) {
            return;
        }
        boolean locked = false;
        try {
            locked = producerInitLock.tryLock(500L, TimeUnit.MILLISECONDS);
            if (locked && activeProducer == broken) {
                activeProducer = null;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                producerInitLock.unlock();
            }
        }
        closeProducerQuietly(broken);
    }

    private static boolean isProducerUnusableState(Throwable cause) {
        Throwable cursor = cause;
        int depth = 0;
        while (cursor != null && depth < MAX_CAUSE_DEPTH) {
            if (cursor instanceof IllegalStateException) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private static void closeProducerQuietly(Producer producer) {
        if (producer == null) {
            return;
        }
        try {
            producer.close();
        } catch (IOException | RuntimeException ignored) {
            // 停机阶段兜底忽略客户端关闭异常，防止阻塞容器优雅退出
        }
    }
}
