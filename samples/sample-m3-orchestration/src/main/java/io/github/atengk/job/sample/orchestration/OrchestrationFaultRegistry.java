package io.github.atengk.job.sample.orchestration;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 演示用无锁故障注入与执行计数注册表（全链路零 {@code synchronized}，兼容虚拟线程）。
 *
 * <p>用于本地端到端演练与自动化冒烟验证：</p>
 * <ul>
 *   <li>在 {@code DynamicSharding} 阶段按分片序号模拟部分分片故障，并在清理故障后校验已成功分片零重算；</li>
 *   <li>在跨微服务 {@code WorkflowDag} 阶段模拟下游清结算拨付故障，并在恢复后验证不可变断点续跑跳过已成功上游。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@Component
public class OrchestrationFaultRegistry {

    private final Set<Integer> failingShardIndices = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean settlementPayoutFail = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, AtomicInteger> executionCounters = new ConcurrentHashMap<>();

    /**
     * 设置需要模拟失败的动态切片序号集合（空集合表示恢复全部正常）。
     */
    public void setFailingShardIndices(Collection<Integer> indices) {
        failingShardIndices.clear();
        if (indices != null) {
            for (Integer idx : indices) {
                if (idx != null && idx >= 0) {
                    failingShardIndices.add(idx);
                }
            }
        }
    }

    public Set<Integer> failingShardIndices() {
        return Collections.unmodifiableSet(new TreeSet<>(failingShardIndices));
    }

    public boolean shouldFailShard(int shardIndex) {
        return failingShardIndices.contains(shardIndex);
    }

    public void setSettlementPayoutFail(boolean enabled) {
        settlementPayoutFail.set(enabled);
    }

    public boolean isSettlementPayoutFailEnabled() {
        return settlementPayoutFail.get();
    }

    /**
     * 累加并返回指定键的执行次数（如 {@code shard:0}、{@code task:batch-extract}）。
     */
    public int recordExecution(String counterKey) {
        return executionCounters.computeIfAbsent(counterKey, ignored -> new AtomicInteger()).incrementAndGet();
    }

    public Map<String, Integer> snapshotCounters() {
        Map<String, Integer> snapshot = new TreeMap<>();
        executionCounters.forEach((key, value) -> snapshot.put(key, value.get()));
        return snapshot;
    }

    public void resetCounters() {
        executionCounters.clear();
    }
}
