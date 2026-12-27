package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.LogLevel;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * 单次 {@code JobExecution} 尝试期间传入 {@link JobHandler} 的轻量上下文对象。
 *
 * <p>不绑定重型 {@code ThreadLocal} 缓存，直接通过回调向日志管线输出结构化条目。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JobContext {

    private final String executionId;
    private final String tenantId;
    private final String definitionKey;
    private final String workerGroup;
    private final int attempt;
    private final long scheduledAt;
    private final String traceParent;
    private final AtomicBoolean cancelled;
    private final BiConsumer<LogLevel, String> logConsumer;

    public JobContext(String executionId,
                      String tenantId,
                      String definitionKey,
                      String workerGroup,
                      int attempt,
                      long scheduledAt,
                      String traceParent,
                      AtomicBoolean cancelled,
                      BiConsumer<LogLevel, String> logConsumer) {
        this.executionId = Objects.requireNonNull(executionId, "executionId 不能为空");
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId 不能为空");
        this.definitionKey = Objects.requireNonNull(definitionKey, "definitionKey 不能为空");
        this.workerGroup = Objects.requireNonNull(workerGroup, "workerGroup 不能为空");
        this.attempt = attempt;
        this.scheduledAt = scheduledAt;
        this.traceParent = traceParent;
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled 不能为空");
        this.logConsumer = Objects.requireNonNull(logConsumer, "logConsumer 不能为空");
    }

    public String executionId() {
        return executionId;
    }

    public String tenantId() {
        return tenantId;
    }

    public String definitionKey() {
        return definitionKey;
    }

    public String workerGroup() {
        return workerGroup;
    }

    public int attempt() {
        return attempt;
    }

    public long scheduledAt() {
        return scheduledAt;
    }

    public String traceParent() {
        return traceParent;
    }

    /**
     * 检查是否收到协作式取消信号（人工中止、{@code CANCEL_PREVIOUS} 或硬超时）。
     *
     * @return 已收到取消信号时返回 {@code true}
     */
    public boolean isCancelled() {
        return cancelled.get() || Thread.currentThread().isInterrupted();
    }

    public void logInfo(String message) {
        log(LogLevel.INFO, message);
    }

    public void logWarn(String message) {
        log(LogLevel.WARN, message);
    }

    public void logError(String message) {
        log(LogLevel.ERROR, message);
    }

    public void log(LogLevel level, String message) {
        if (message == null) {
            return;
        }
        logConsumer.accept(level == null ? LogLevel.INFO : level, message);
    }
}
