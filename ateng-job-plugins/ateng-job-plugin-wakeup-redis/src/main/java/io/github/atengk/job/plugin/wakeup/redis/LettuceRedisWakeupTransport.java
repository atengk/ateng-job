package io.github.atengk.job.plugin.wakeup.redis;

import io.lettuce.core.AbstractRedisClient;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionStateListener;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.SlotHash;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.event.ClusterTopologyChangedEvent;
import io.lettuce.core.cluster.models.partitions.Partitions;
import io.lettuce.core.cluster.models.partitions.RedisClusterNode;
import io.lettuce.core.cluster.pubsub.RedisClusterPubSubAdapter;
import io.lettuce.core.cluster.pubsub.StatefulRedisClusterPubSubConnection;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.resource.Delay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;

import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于 MIT 协议 Lettuce 6 的无状态 Redis Pub/Sub 异步传输实现。
 *
 * <p>核心工程设计：
 * <ol>
 *   <li>发布与订阅物理拆分为两条独立连接，避免连接进入 {@code SUBSCRIBE}/{@code SSUBSCRIBE} 模式后拒绝 {@code PUBLISH}；</li>
 *   <li>使用单一 {@link AtomicInteger} 位掩码状态字原子追踪双连接健康度与降级位，彻底消除双 EventLoop 交错竞态；</li>
 *   <li>启用 {@code autoReconnect=true} 与 {@code DisconnectedBehavior.REJECT_COMMANDS}，
 *       Redis 断连期间绝不堆积命令引发 OOM 或恢复后旧信号风暴；</li>
 *   <li>Redis 7+ Cluster 分片广播（{@code SPUBLISH}/{@code SSUBSCRIBE}）精准记录每频道所在分片主节点与子连接生命周期，
 *       配合 {@link ClusterTopologyChangedEvent} 在分片重启、主从切换与槽位迁移后自动完成退旧订新；</li>
 *   <li>复用宿主 {@link ClientResources} 时严格守住资源归属权，停机仅关闭插件自有资源；全程零 {@code synchronized}。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class LettuceRedisWakeupTransport implements RedisWakeupTransport {

    private static final Logger log = LoggerFactory.getLogger(LettuceRedisWakeupTransport.class);
    private static final Duration CLUSTER_TOPOLOGY_REFRESH_PERIOD = Duration.ofSeconds(30);

    // 原子连接状态位掩码：BIT_SUB(订阅就绪) | BIT_PUB(发布就绪) | BIT_DEGRADED(已进入降级待恢复态)
    private static final int BIT_SUB = 1;
    private static final int BIT_PUB = 1 << 1;
    private static final int BIT_DEGRADED = 1 << 2;
    private static final int ALL_UP = BIT_SUB | BIT_PUB;

    private final RedisWakeupConfig config;
    private final ClientResources sharedClientResources;
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger connState = new AtomicInteger(0);
    private final AtomicReference<Throwable> lastException = new AtomicReference<>();

    // Redis Cluster 分片 Pub/Sub 追踪：channel -> 已订阅主节点 nodeId，及已建立的分片 PubSub 子连接集合
    private final ConcurrentHashMap<String, String> clusterChannelNodeMap = new ConcurrentHashMap<>();
    private final Set<RedisChannelHandler<?, ?>> activeClusterShardSubConns = ConcurrentHashMap.newKeySet();

    private volatile ClientResources ownedClientResources;
    private volatile AbstractRedisClient client;
    private volatile Disposable topologyEventSubscription;
    private volatile StatefulRedisConnection<String, String> standalonePublishConn;
    private volatile StatefulRedisPubSubConnection<String, String> standaloneSubscribeConn;
    private volatile StatefulRedisClusterConnection<String, String> clusterPublishConn;
    private volatile StatefulRedisClusterPubSubConnection<String, String> clusterSubscribeConn;
    private volatile Listener activeListener;

    /**
     * 使用插件独立 {@link ClientResources} 构造传输层。
     */
    public LettuceRedisWakeupTransport(RedisWakeupConfig config) {
        this(config, null);
    }

    /**
     * 构造传输层；当 {@code sharedClientResources} 非空时复用宿主 Netty EventLoop 等基础设施资源，
     * 并在插件关闭时保留宿主资源存活。
     */
    public LettuceRedisWakeupTransport(RedisWakeupConfig config, ClientResources sharedClientResources) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.sharedClientResources = sharedClientResources;
    }

    @Override
    public void connect(Listener listener) {
        Objects.requireNonNull(listener, "listener 不能为空");
        if (closed.get()) {
            throw new IllegalStateException("LettuceRedisWakeupTransport 已关闭");
        }

        lifecycleLock.lock();
        try {
            if (closed.get()) {
                throw new IllegalStateException("LettuceRedisWakeupTransport 已关闭");
            }
            this.activeListener = listener;
            closeConnectionsOnly();

            ClientResources resources = ensureClientResources();
            List<RedisURI> uris = config.toRedisUris();

            if (config.topologyMode() == RedisWakeupConfig.TopologyMode.CLUSTER) {
                connectCluster(resources, uris, listener);
            } else {
                connectStandaloneOrSentinel(resources, uris.get(0), listener);
            }
        } catch (RuntimeException ex) {
            connState.set(BIT_DEGRADED);
            closeConnectionsOnly();
            throw ex;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void connectStandaloneOrSentinel(ClientResources resources, RedisURI uri, Listener listener) {
        RedisClient redisClient;
        if (this.client instanceof RedisClient existing) {
            redisClient = existing;
        } else {
            redisClient = RedisClient.create(resources, uri);
            redisClient.setOptions(buildStandaloneClientOptions());
            redisClient.addListener(new ConnectionLifecycleBridge());
            this.client = redisClient;
        }

        // 先在局部变量完成双连接建立，任一失败时不挂载成员字段，避免触发误判 onDisconnected
        StatefulRedisPubSubConnection<String, String> subConn = null;
        StatefulRedisConnection<String, String> pubConn = null;
        try {
            subConn = redisClient.connectPubSub();
            subConn.addListener(new RedisPubSubAdapter<>() {
                @Override
                public void message(String channel, String message) {
                    listener.onMessage(channel, message);
                }

                @Override
                public void smessage(String channel, String message) {
                    listener.onMessage(channel, message);
                }
            });
            pubConn = redisClient.connect();
            if (!subConn.isOpen() || !pubConn.isOpen()) {
                throw new IllegalStateException("Redis 连接建立后已意外断开");
            }
            this.standaloneSubscribeConn = subConn;
            this.standalonePublishConn = pubConn;
            this.connState.set(ALL_UP);
            this.lastException.set(null);
            // 二次复核发布期间是否瞬断
            if (!subConn.isOpen() || !pubConn.isOpen()) {
                throw new IllegalStateException("Redis 连接在初始化阶段闪断");
            }
        } catch (RuntimeException ex) {
            this.standaloneSubscribeConn = null;
            this.standalonePublishConn = null;
            closeQuietly(pubConn);
            closeQuietly(subConn);
            throw ex;
        }
    }

    private void connectCluster(ClientResources resources, List<RedisURI> uris, Listener listener) {
        RedisClusterClient clusterClient;
        if (this.client instanceof RedisClusterClient existing) {
            clusterClient = existing;
        } else {
            clusterClient = RedisClusterClient.create(resources, uris);
            clusterClient.setOptions(buildClusterClientOptions());
            clusterClient.addListener(new ConnectionLifecycleBridge());
            this.client = clusterClient;
            subscribeClusterTopologyEvents(resources);
        }

        StatefulRedisClusterPubSubConnection<String, String> subConn = null;
        StatefulRedisClusterConnection<String, String> pubConn = null;
        try {
            subConn = clusterClient.connectPubSub();
            // 开启节点级消息传播，确保按分片主节点注册的 SSUBSCRIBE 回调汇聚至统一监听器
            subConn.setNodeMessagePropagation(true);
            subConn.addListener(new RedisClusterPubSubAdapter<>() {
                @Override
                public void message(RedisClusterNode node, String channel, String message) {
                    listener.onMessage(channel, message);
                }

                @Override
                public void smessage(RedisClusterNode node, String channel, String message) {
                    listener.onMessage(channel, message);
                }
            });
            pubConn = clusterClient.connect();
            if (!subConn.isOpen() || !pubConn.isOpen()) {
                throw new IllegalStateException("Redis Cluster 连接建立后已意外断开");
            }
            this.clusterSubscribeConn = subConn;
            this.clusterPublishConn = pubConn;
            this.connState.set(ALL_UP);
            this.lastException.set(null);
            if (!subConn.isOpen() || !pubConn.isOpen()) {
                throw new IllegalStateException("Redis Cluster 连接在初始化阶段闪断");
            }
        } catch (RuntimeException ex) {
            this.clusterSubscribeConn = null;
            this.clusterPublishConn = null;
            closeQuietly(pubConn);
            closeQuietly(subConn);
            throw ex;
        }
    }

    private void subscribeClusterTopologyEvents(ClientResources resources) {
        if (this.topologyEventSubscription != null || resources.eventBus() == null) {
            return;
        }
        this.topologyEventSubscription = resources.eventBus().get()
                .filter(ClusterTopologyChangedEvent.class::isInstance)
                .cast(ClusterTopologyChangedEvent.class)
                .subscribe(this::onClusterTopologyChanged,
                        err -> log.debug("Redis Cluster 拓扑事件监听流异常，已忽略: {}", err.getMessage()));
    }

    /**
     * Cluster 发生主从切换或槽位迁移时，检测已分片订阅的频道是否变更主节点并主动触发重对账。
     */
    private void onClusterTopologyChanged(ClusterTopologyChangedEvent event) {
        if (closed.get() || !config.shardedPubSub() || clusterChannelNodeMap.isEmpty()) {
            return;
        }
        StatefulRedisClusterPubSubConnection<String, String> sub = this.clusterSubscribeConn;
        if (sub == null || !sub.isOpen()) {
            return;
        }
        Partitions partitions = sub.getPartitions();
        if (partitions == null) {
            return;
        }
        boolean masterMoved = false;
        for (Map.Entry<String, String> entry : clusterChannelNodeMap.entrySet()) {
            RedisClusterNode currentMaster = partitions.getMasterBySlot(SlotHash.getSlot(entry.getKey()));
            if (currentMaster == null || !entry.getValue().equals(currentMaster.getNodeId())) {
                masterMoved = true;
                break;
            }
        }
        if (masterMoved) {
            log.info("检测到 Redis Cluster 分片主节点或槽位变更，触发分片唤醒订阅自动迁移对账");
            Listener listener = this.activeListener;
            if (listener != null) {
                listener.onConnected();
            }
        }
    }

    private ClientOptions buildStandaloneClientOptions() {
        return ClientOptions.builder()
                .autoReconnect(true)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .socketOptions(SocketOptions.builder()
                        .connectTimeout(config.connectTimeout())
                        .keepAlive(true)
                        .build())
                .timeoutOptions(TimeoutOptions.enabled(config.commandTimeout()))
                .build();
    }

    private ClusterClientOptions buildClusterClientOptions() {
        return ClusterClientOptions.builder()
                .autoReconnect(true)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .socketOptions(SocketOptions.builder()
                        .connectTimeout(config.connectTimeout())
                        .keepAlive(true)
                        .build())
                .timeoutOptions(TimeoutOptions.enabled(config.commandTimeout()))
                .topologyRefreshOptions(ClusterTopologyRefreshOptions.builder()
                        .enableAllAdaptiveRefreshTriggers()
                        .enablePeriodicRefresh(CLUSTER_TOPOLOGY_REFRESH_PERIOD)
                        .build())
                .build();
    }

    private ClientResources ensureClientResources() {
        if (sharedClientResources != null) {
            return sharedClientResources;
        }
        if (ownedClientResources == null) {
            ownedClientResources = DefaultClientResources.builder()
                    .reconnectDelay(Delay.exponential(
                            config.initialReconnectBackoff(),
                            config.maxReconnectBackoff(),
                            2,
                            TimeUnit.MILLISECONDS))
                    .build();
        }
        return ownedClientResources;
    }

    @Override
    public CompletionStage<Void> publishAsync(String channel, String payload, boolean sharded) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Redis 唤醒传输已关闭"));
        }
        try {
            if (config.topologyMode() == RedisWakeupConfig.TopologyMode.CLUSTER) {
                StatefulRedisClusterConnection<String, String> conn = this.clusterPublishConn;
                if (conn == null || !conn.isOpen()) {
                    return CompletableFuture.failedFuture(new IllegalStateException("Redis Cluster 发布连接未就绪"));
                }
                return (sharded ? conn.async().spublish(channel, payload) : conn.async().publish(channel, payload))
                        .thenApply(ignored -> null);
            }
            StatefulRedisConnection<String, String> conn = this.standalonePublishConn;
            if (conn == null || !conn.isOpen()) {
                return CompletableFuture.failedFuture(new IllegalStateException("Redis 发布连接未就绪"));
            }
            return (sharded ? conn.async().spublish(channel, payload) : conn.async().publish(channel, payload))
                    .thenApply(ignored -> null);
        } catch (Throwable ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    @Override
    public CompletionStage<Void> subscribeAsync(Collection<String> channels, boolean sharded) {
        if (channels == null || channels.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Redis 唤醒传输已关闭"));
        }
        try {
            if (config.topologyMode() == RedisWakeupConfig.TopologyMode.CLUSTER) {
                StatefulRedisClusterPubSubConnection<String, String> sub = this.clusterSubscribeConn;
                if (sub == null || !sub.isOpen()) {
                    return CompletableFuture.failedFuture(new IllegalStateException("Redis Cluster 订阅连接未就绪"));
                }
                return sharded
                        ? executeClusterShardedSubscribe(sub, channels)
                        : sub.async().subscribe(channels.toArray(String[]::new));
            }
            StatefulRedisPubSubConnection<String, String> sub = this.standaloneSubscribeConn;
            if (sub == null || !sub.isOpen()) {
                return CompletableFuture.failedFuture(new IllegalStateException("Redis 订阅连接未就绪"));
            }
            String[] array = channels.toArray(String[]::new);
            return sharded ? sub.async().ssubscribe(array) : sub.async().subscribe(array);
        } catch (Throwable ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    @Override
    public CompletionStage<Void> unsubscribeAsync(Collection<String> channels, boolean sharded) {
        if (channels == null || channels.isEmpty() || closed.get()) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            if (config.topologyMode() == RedisWakeupConfig.TopologyMode.CLUSTER) {
                StatefulRedisClusterPubSubConnection<String, String> sub = this.clusterSubscribeConn;
                if (sub == null || !sub.isOpen()) {
                    clusterChannelNodeMap.keySet().removeAll(channels);
                    return CompletableFuture.completedFuture(null);
                }
                return sharded
                        ? executeClusterShardedUnsubscribe(sub, channels)
                        : sub.async().unsubscribe(channels.toArray(String[]::new));
            }
            StatefulRedisPubSubConnection<String, String> sub = this.standaloneSubscribeConn;
            if (sub == null || !sub.isOpen()) {
                return CompletableFuture.completedFuture(null);
            }
            String[] array = channels.toArray(String[]::new);
            return sharded ? sub.async().sunsubscribe(array) : sub.async().unsubscribe(array);
        } catch (Throwable ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    /**
     * Redis 7+ 集群分片订阅：严格按 CRC16 槽位路由至目标主节点；若槽位尚无主节点则返回失败触发上层退避重试，
     * 绝不向随机顶层节点发送违协议 {@code SSUBSCRIBE} 造成 {@code MOVED}。若该频道之前订在旧主节点，则同步退旧订新。
     */
    private CompletionStage<Void> executeClusterShardedSubscribe(
            StatefulRedisClusterPubSubConnection<String, String> sub,
            Collection<String> channels) {
        Partitions partitions = sub.getPartitions();
        if (partitions == null || partitions.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Redis Cluster 拓扑分区表尚未就绪"));
        }
        Map<String, List<String>> subscribeByNode = new LinkedHashMap<>();
        Map<String, List<String>> staleUnsubByNode = new LinkedHashMap<>();
        for (String channel : channels) {
            int slot = SlotHash.getSlot(channel);
            RedisClusterNode master = partitions.getMasterBySlot(slot);
            if (master == null || master.getNodeId() == null) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Redis Cluster 未找到频道槽位主节点: slot=" + slot));
            }
            String targetNodeId = master.getNodeId();
            String previousNodeId = clusterChannelNodeMap.get(channel);
            if (previousNodeId != null && !previousNodeId.equals(targetNodeId)) {
                staleUnsubByNode.computeIfAbsent(previousNodeId, k -> new ArrayList<>()).add(channel);
            }
            subscribeByNode.computeIfAbsent(targetNodeId, k -> new ArrayList<>()).add(channel);
        }

        // 尽力清理旧主节点上的迁移前订阅，不阻塞新主节点订阅
        for (Map.Entry<String, List<String>> stale : staleUnsubByNode.entrySet()) {
            String[] staleArr = stale.getValue().toArray(String[]::new);
            sub.getConnectionAsync(stale.getKey())
                    .thenCompose(nodeConn -> nodeConn.async().sunsubscribe(staleArr))
                    .whenComplete((ignored, err) -> {
                        if (err != null) {
                            log.debug("清理旧分片节点 [{}] 迁移前订阅异常，已忽略: {}", stale.getKey(), err.getMessage());
                        }
                    });
        }

        List<CompletableFuture<Void>> futures = new ArrayList<>(subscribeByNode.size());
        for (Map.Entry<String, List<String>> entry : subscribeByNode.entrySet()) {
            String nodeId = entry.getKey();
            List<String> nodeChannels = entry.getValue();
            String[] nodeArr = nodeChannels.toArray(String[]::new);
            CompletableFuture<Void> nodeFuture = sub.getConnectionAsync(nodeId)
                    .thenCompose(nodeConn -> {
                        if (nodeConn instanceof RedisChannelHandler<?, ?> handler) {
                            activeClusterShardSubConns.add(handler);
                        }
                        return nodeConn.async().ssubscribe(nodeArr).toCompletableFuture()
                                .thenRun(() -> {
                                    for (String ch : nodeChannels) {
                                        clusterChannelNodeMap.put(ch, nodeId);
                                    }
                                });
                    });
            futures.add(nodeFuture);
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    /**
     * Redis 7+ 集群分片退订：优先定向发往当初实际记录的 {@code nodeId}，防止槽位迁移后在旧主节点残留幽灵订阅。
     */
    private CompletionStage<Void> executeClusterShardedUnsubscribe(
            StatefulRedisClusterPubSubConnection<String, String> sub,
            Collection<String> channels) {
        Partitions partitions = sub.getPartitions();
        Map<String, List<String>> byNode = new LinkedHashMap<>();
        for (String channel : channels) {
            String recordedNodeId = clusterChannelNodeMap.remove(channel);
            String targetNodeId = recordedNodeId;
            if (targetNodeId == null && partitions != null) {
                RedisClusterNode master = partitions.getMasterBySlot(SlotHash.getSlot(channel));
                if (master != null) {
                    targetNodeId = master.getNodeId();
                }
            }
            if (targetNodeId != null) {
                byNode.computeIfAbsent(targetNodeId, k -> new ArrayList<>()).add(channel);
            }
        }
        if (byNode.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>(byNode.size());
        for (Map.Entry<String, List<String>> entry : byNode.entrySet()) {
            String[] nodeArr = entry.getValue().toArray(String[]::new);
            CompletableFuture<Void> nodeFuture = sub.getConnectionAsync(entry.getKey())
                    .thenCompose(nodeConn -> nodeConn.async().sunsubscribe(nodeArr).toCompletableFuture())
                    .exceptionally(ex -> {
                        log.debug("退订分片节点 [{}] 频道异常，已忽略: {}", entry.getKey(), ex.getMessage());
                        return null;
                    });
            futures.add(nodeFuture);
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    @Override
    public boolean isConnected() {
        if (closed.get() || (connState.get() & ALL_UP) != ALL_UP) {
            return false;
        }
        if (config.topologyMode() == RedisWakeupConfig.TopologyMode.CLUSTER) {
            StatefulRedisClusterPubSubConnection<String, String> sub = this.clusterSubscribeConn;
            StatefulRedisClusterConnection<String, String> pub = this.clusterPublishConn;
            return sub != null && sub.isOpen() && pub != null && pub.isOpen();
        }
        StatefulRedisPubSubConnection<String, String> sub = this.standaloneSubscribeConn;
        StatefulRedisConnection<String, String> pub = this.standalonePublishConn;
        return sub != null && sub.isOpen() && pub != null && pub.isOpen();
    }

    /**
     * 判断当前是否复用外部共享的宿主 {@link ClientResources}。
     */
    boolean usesSharedClientResources() {
        return sharedClientResources != null;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connState.set(0);
        lifecycleLock.lock();
        try {
            Disposable topoSub = this.topologyEventSubscription;
            this.topologyEventSubscription = null;
            if (topoSub != null) {
                try {
                    topoSub.dispose();
                } catch (Exception ignored) {
                    // 忽略关闭期取消订阅异常
                }
            }
            closeConnectionsOnly();
            AbstractRedisClient currentClient = this.client;
            this.client = null;
            if (currentClient != null) {
                try {
                    currentClient.shutdown(
                            config.shutdownQuietPeriod().toMillis(),
                            config.shutdownTimeout().toMillis(),
                            TimeUnit.MILLISECONDS);
                } catch (Exception ex) {
                    log.debug("关闭 Lettuce 客户端时出现异常，已忽略", ex);
                }
            }
            // 仅释放插件自建的 ClientResources；复用宿主共享资源时绝不关闭，避免破坏业务连接池
            ClientResources owned = this.ownedClientResources;
            this.ownedClientResources = null;
            if (owned != null) {
                try {
                    owned.shutdown(
                            config.shutdownQuietPeriod().toMillis(),
                            config.shutdownTimeout().toMillis(),
                            TimeUnit.MILLISECONDS).get(config.shutdownTimeout().toMillis() + 1000L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    log.debug("等待插件自有 ClientResources 关闭时被中断", ex);
                } catch (Exception ex) {
                    log.debug("关闭插件自有 ClientResources 时出现异常，已忽略", ex);
                }
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 先摘除成员引用置 {@code null} 再关闭底层连接，杜绝主动关闭阶段误触发 {@link ConnectionLifecycleBridge}。
     */
    private void closeConnectionsOnly() {
        StatefulRedisConnection<String, String> pub = this.standalonePublishConn;
        StatefulRedisPubSubConnection<String, String> sub = this.standaloneSubscribeConn;
        StatefulRedisClusterConnection<String, String> clusterPub = this.clusterPublishConn;
        StatefulRedisClusterPubSubConnection<String, String> clusterSub = this.clusterSubscribeConn;

        this.standalonePublishConn = null;
        this.standaloneSubscribeConn = null;
        this.clusterPublishConn = null;
        this.clusterSubscribeConn = null;
        this.clusterChannelNodeMap.clear();
        this.activeClusterShardSubConns.clear();

        closeQuietly(pub);
        closeQuietly(sub);
        closeQuietly(clusterPub);
        closeQuietly(clusterSub);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // 关闭连接失败不影响停机或重连
        }
    }

    private boolean isSubscribeConnection(RedisChannelHandler<?, ?> connection) {
        return connection != null
                && (connection == this.standaloneSubscribeConn || connection == this.clusterSubscribeConn);
    }

    private boolean isPublishConnection(RedisChannelHandler<?, ?> connection) {
        return connection != null
                && (connection == this.standalonePublishConn || connection == this.clusterPublishConn);
    }

    private boolean isClusterShardSubConnection(RedisChannelHandler<?, ?> connection) {
        return connection != null && activeClusterShardSubConns.contains(connection);
    }

    /**
     * 监听 Lettuce 底层订阅、发布及 Cluster 分片子连接的断连与重连事件，采用单状态字原子 CAS 迁移，全程零阻塞。
     */
    private final class ConnectionLifecycleBridge implements RedisConnectionStateListener {

        @Override
        public void onRedisConnected(RedisChannelHandler<?, ?> connection, SocketAddress socketAddress) {
            if (closed.get()) {
                return;
            }
            if (isClusterShardSubConnection(connection)) {
                Listener listener = activeListener;
                if (listener != null) {
                    listener.onConnected();
                }
                return;
            }
            int bit;
            if (isSubscribeConnection(connection)) {
                bit = BIT_SUB;
            } else if (isPublishConnection(connection)) {
                bit = BIT_PUB;
            } else {
                return;
            }
            boolean shouldNotifyRecovered = false;
            while (true) {
                int current = connState.get();
                int updated = current | bit;
                boolean recoveredNow = (current & BIT_DEGRADED) != 0 && (updated & ALL_UP) == ALL_UP;
                if (recoveredNow) {
                    updated = ALL_UP;
                }
                if (connState.compareAndSet(current, updated)) {
                    shouldNotifyRecovered = recoveredNow;
                    break;
                }
            }
            if (shouldNotifyRecovered) {
                lastException.set(null);
                Listener listener = activeListener;
                if (listener != null) {
                    listener.onConnected();
                }
            }
        }

        @Override
        public void onRedisDisconnected(RedisChannelHandler<?, ?> connection) {
            if (closed.get()) {
                return;
            }
            if (isClusterShardSubConnection(connection)) {
                activeClusterShardSubConns.remove(connection);
                clusterChannelNodeMap.clear();
                Throwable cause = lastException.getAndSet(null);
                Listener listener = activeListener;
                if (listener != null) {
                    listener.onDisconnected(cause);
                }
                return;
            }
            int bit;
            if (isSubscribeConnection(connection)) {
                bit = BIT_SUB;
                clusterChannelNodeMap.clear();
            } else if (isPublishConnection(connection)) {
                bit = BIT_PUB;
            } else {
                return;
            }
            boolean shouldNotifyDegraded = false;
            while (true) {
                int current = connState.get();
                int updated = (current & ~bit) | BIT_DEGRADED;
                boolean newlyDegraded = (current & BIT_DEGRADED) == 0;
                if (connState.compareAndSet(current, updated)) {
                    shouldNotifyDegraded = newlyDegraded;
                    break;
                }
            }
            if (shouldNotifyDegraded) {
                Throwable cause = lastException.getAndSet(null);
                Listener listener = activeListener;
                if (listener != null) {
                    listener.onDisconnected(cause);
                }
            }
        }

        @Override
        public void onRedisExceptionCaught(RedisChannelHandler<?, ?> connection, Throwable cause) {
            if (closed.get() || cause == null) {
                return;
            }
            if (!isSubscribeConnection(connection)
                    && !isPublishConnection(connection)
                    && !isClusterShardSubConnection(connection)) {
                return;
            }
            // 暂存真实根因（如 WRONGPASS/NOAUTH/TLS 握手失败/连接重置），随断连事件上报给上层限频告警
            lastException.set(cause);
            log.debug("Redis 唤醒连接捕获底层异常: {}", cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName());
        }
    }
}
