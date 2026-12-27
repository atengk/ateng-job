package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobExecutionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 组合式 {@link JobObservationListener}，按注册顺序安全广播并按逆序关闭 {@link ExecutionScope}。
 *
 * <p>任一监听器抛出异常都会被隔离记录，不会阻断后续监听器或主调度状态机。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class CompositeJobObservationListener implements JobObservationListener {

    private static final Logger log = LoggerFactory.getLogger(CompositeJobObservationListener.class);

    private final List<JobObservationListener> listeners;

    public CompositeJobObservationListener(Collection<? extends JobObservationListener> listeners) {
        if (listeners == null || listeners.isEmpty()) {
            this.listeners = List.of();
        } else {
            List<JobObservationListener> copy = new ArrayList<>(listeners.size());
            for (JobObservationListener listener : listeners) {
                if (listener != null && listener != JobObservationListener.noop()) {
                    copy.add(listener);
                }
            }
            this.listeners = List.copyOf(copy);
        }
    }

    public static JobObservationListener of(Collection<? extends JobObservationListener> listeners) {
        CompositeJobObservationListener composite = new CompositeJobObservationListener(listeners);
        if (composite.listeners.isEmpty()) {
            return JobObservationListener.noop();
        }
        if (composite.listeners.size() == 1) {
            return composite.listeners.get(0);
        }
        return composite;
    }

    @Override
    public void onEnqueue(String tenantId, String definitionKey, String workerGroup, boolean wakeupNeeded) {
        for (JobObservationListener listener : listeners) {
            try {
                listener.onEnqueue(tenantId, definitionKey, workerGroup, wakeupNeeded);
            } catch (Exception e) {
                log.warn("观测监听器 onEnqueue 回调异常: {}", listener.getClass().getSimpleName(), e);
            }
        }
    }

    @Override
    public void onClaimed(String workerGroup, int count) {
        for (JobObservationListener listener : listeners) {
            try {
                listener.onClaimed(workerGroup, count);
            } catch (Exception e) {
                log.warn("观测监听器 onClaimed 回调异常: {}", listener.getClass().getSimpleName(), e);
            }
        }
    }

    @Override
    public ExecutionScope beforeExecute(JobContext context) {
        List<ExecutionScope> opened = new ArrayList<>(listeners.size());
        for (JobObservationListener listener : listeners) {
            try {
                ExecutionScope scope = listener.beforeExecute(context);
                if (scope != null && scope != ExecutionScope.NOOP) {
                    opened.add(scope);
                }
            } catch (Exception e) {
                log.warn("观测监听器 beforeExecute 回调异常: {}", listener.getClass().getSimpleName(), e);
            }
        }
        if (opened.isEmpty()) {
            return ExecutionScope.NOOP;
        }
        return () -> {
            // 按 LIFO 逆序关闭作用域，保持 MDC / Observation 嵌套配对完整
            for (int i = opened.size() - 1; i >= 0; i--) {
                try {
                    opened.get(i).close();
                } catch (Exception e) {
                    log.warn("关闭观测作用域异常", e);
                }
            }
        };
    }

    @Override
    public void onCompleted(String tenantId,
                            String definitionKey,
                            String workerGroup,
                            JobExecutionStatus status,
                            long durationMs) {
        for (JobObservationListener listener : listeners) {
            try {
                listener.onCompleted(tenantId, definitionKey, workerGroup, status, durationMs);
            } catch (Exception e) {
                log.warn("观测监听器 onCompleted 回调异常: {}", listener.getClass().getSimpleName(), e);
            }
        }
    }

    @Override
    public void onRetried(String tenantId, String definitionKey, String workerGroup) {
        for (JobObservationListener listener : listeners) {
            try {
                listener.onRetried(tenantId, definitionKey, workerGroup);
            } catch (Exception e) {
                log.warn("观测监听器 onRetried 回调异常: {}", listener.getClass().getSimpleName(), e);
            }
        }
    }

    @Override
    public void onScheduleScan(int advancedCount) {
        for (JobObservationListener listener : listeners) {
            try {
                listener.onScheduleScan(advancedCount);
            } catch (Exception e) {
                log.warn("观测监听器 onScheduleScan 回调异常: {}", listener.getClass().getSimpleName(), e);
            }
        }
    }

    @Override
    public void onLeaseSweep(int recoveredCount, int failedCount, int cancelledCount) {
        for (JobObservationListener listener : listeners) {
            try {
                listener.onLeaseSweep(recoveredCount, failedCount, cancelledCount);
            } catch (Exception e) {
                log.warn("观测监听器 onLeaseSweep 回调异常: {}", listener.getClass().getSimpleName(), e);
            }
        }
    }
}
