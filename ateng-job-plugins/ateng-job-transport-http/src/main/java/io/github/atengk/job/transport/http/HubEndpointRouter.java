package io.github.atengk.job.transport.http;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 多 {@code ateng-job-server} 中心节点轮询负载均衡与短熔断切流路由器。
 *
 * <p>当某个中心地址连续出现网络不可达或 5xx 故障达到阈值时，在短熔断窗口内优先跳过该地址切流至其余健康中心；
 * 熔断窗口过期或全部中心均处于熔断态时自动进入半开探活，杜绝集群短暂闪断后永久锁死。
 * 全程采用 {@link ReentrantLock} 与原子游标，零 {@code synchronized}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HubEndpointRouter {

    private static final Logger log = LoggerFactory.getLogger(HubEndpointRouter.class);

    private final List<URI> endpoints;
    private final Map<URI, EndpointHealth> healthByUri;
    private final int failureThreshold;
    private final long openDurationNanos;
    private final LongSupplier nanoTimeSource;
    private final AtomicInteger roundRobinCursor = new AtomicInteger(0);

    public HubEndpointRouter(List<URI> endpoints, int failureThreshold, Duration openDuration) {
        this(endpoints, failureThreshold, openDuration, System::nanoTime);
    }

    HubEndpointRouter(List<URI> endpoints,
                      int failureThreshold,
                      Duration openDuration,
                      LongSupplier nanoTimeSource) {
        if (endpoints == null || endpoints.isEmpty()) {
            throw new IllegalArgumentException("endpoints 不能为空");
        }
        if (failureThreshold <= 0) {
            throw new IllegalArgumentException("failureThreshold 必须 > 0");
        }
        Objects.requireNonNull(openDuration, "openDuration 不能为空");
        this.endpoints = List.copyOf(endpoints);
        this.failureThreshold = failureThreshold;
        this.openDurationNanos = Math.max(1L, openDuration.toNanos());
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource 不能为空");

        Map<URI, EndpointHealth> map = new LinkedHashMap<>();
        for (URI uri : this.endpoints) {
            map.put(uri, new EndpointHealth());
        }
        this.healthByUri = Map.copyOf(map);
    }

    /**
     * 按轮询序返回当前候选中心地址列表：优先仅返回未熔断的健康中心；若全部中心均处于熔断期，
     * 则返回全部地址用于半开探活恢复。
     */
    public List<URI> selectCandidates() {
        int size = endpoints.size();
        int start = Math.floorMod(roundRobinCursor.getAndIncrement(), size);
        long nowNanos = nanoTimeSource.getAsLong();

        List<URI> healthy = new ArrayList<>(size);
        List<URI> allOrdered = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            URI candidate = endpoints.get((start + i) % size);
            allOrdered.add(candidate);
            if (!isCircuitOpenAt(candidate, nowNanos)) {
                healthy.add(candidate);
            }
        }
        return healthy.isEmpty() ? allOrdered : healthy;
    }

    /**
     * 标记目标中心成功响应（含 2xx 与业务/鉴权 4xx），清零连续失败计数并关闭熔断。
     */
    public void recordSuccess(URI endpoint) {
        EndpointHealth health = healthByUri.get(endpoint);
        if (health == null) {
            return;
        }
        health.lock.lock();
        try {
            health.consecutiveFailures = 0;
            health.openUntilNanos = 0L;
        } finally {
            health.lock.unlock();
        }
    }

    /**
     * 标记目标中心发生网络故障或 5xx 不可用；连续失败达阈值时开启短熔断窗口。
     */
    public void recordFailure(URI endpoint) {
        EndpointHealth health = healthByUri.get(endpoint);
        if (health == null) {
            return;
        }
        long nowNanos = nanoTimeSource.getAsLong();
        boolean openedNow = false;
        int failures;
        health.lock.lock();
        try {
            health.consecutiveFailures++;
            failures = health.consecutiveFailures;
            if (failures >= failureThreshold) {
                health.openUntilNanos = nowNanos + openDurationNanos;
                openedNow = true;
            }
        } finally {
            health.lock.unlock();
        }
        if (openedNow && endpoints.size() > 1) {
            log.warn("ateng-job 远程中心节点 [{}] 连续失败 {} 次，已进入短熔断窗口自动切流至其他健康中心",
                    endpoint, failures);
        }
    }

    /**
     * 查询指定中心地址当前是否处于短熔断窗口内。
     */
    public boolean isCircuitOpen(URI endpoint) {
        return isCircuitOpenAt(endpoint, nanoTimeSource.getAsLong());
    }

    private boolean isCircuitOpenAt(URI endpoint, long nowNanos) {
        EndpointHealth health = healthByUri.get(endpoint);
        if (health == null) {
            return false;
        }
        health.lock.lock();
        try {
            return health.openUntilNanos != 0L && (health.openUntilNanos - nowNanos) > 0L;
        } finally {
            health.lock.unlock();
        }
    }

    private static final class EndpointHealth {
        private final ReentrantLock lock = new ReentrantLock();
        private int consecutiveFailures = 0;
        private long openUntilNanos = 0L;
    }
}
