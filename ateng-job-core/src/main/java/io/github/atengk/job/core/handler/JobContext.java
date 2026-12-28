package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.LogLevel;

import java.io.PrintWriter;
import java.io.StringWriter;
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
    private final BiConsumer<LogLevel, String> externalLogConsumer;
    private final JobLogger logger;

    public JobContext(String executionId,
                      String tenantId,
                      String definitionKey,
                      String workerGroup,
                      int attempt,
                      long scheduledAt,
                      String traceParent,
                      AtomicBoolean cancelled,
                      BiConsumer<LogLevel, String> logConsumer) {
        this(executionId, tenantId, definitionKey, workerGroup, attempt, scheduledAt, traceParent,
                cancelled, logConsumer, logConsumer);
    }

    /**
     * 构造带独立外部桥接日志消费者（仅写持久化 {@code JobLogStore}、不回写宿主 SLF4J）的执行上下文，
     * 避免同时启用 SLF4J 镜像与 Logback MDC 桥接时产生重复输出或递归回环。
     */
    public JobContext(String executionId,
                      String tenantId,
                      String definitionKey,
                      String workerGroup,
                      int attempt,
                      long scheduledAt,
                      String traceParent,
                      AtomicBoolean cancelled,
                      BiConsumer<LogLevel, String> logConsumer,
                      BiConsumer<LogLevel, String> externalLogConsumer) {
        this.executionId = Objects.requireNonNull(executionId, "executionId 不能为空");
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId 不能为空");
        this.definitionKey = Objects.requireNonNull(definitionKey, "definitionKey 不能为空");
        this.workerGroup = Objects.requireNonNull(workerGroup, "workerGroup 不能为空");
        this.attempt = attempt;
        this.scheduledAt = scheduledAt;
        this.traceParent = traceParent;
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled 不能为空");
        this.logConsumer = Objects.requireNonNull(logConsumer, "logConsumer 不能为空");
        this.externalLogConsumer = Objects.requireNonNull(externalLogConsumer, "externalLogConsumer 不能为空");
        this.logger = new ContextJobLogger();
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

    /**
     * 获取当前执行上下文的结构化日志写入门面（支持 {@code info}/{@code warn}/{@code error} 及 {@code {}} 占位符）。
     *
     * @return 结构化日志写入器
     */
    public JobLogger log() {
        return logger;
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

    /**
     * 按指定日志级别写入业务结构化日志。
     *
     * <p>{@link LogLevel#SYSTEM} 为引擎与存储层保留级别（用于软上限截断提示等系统事件），
     * 业务层传入 {@code SYSTEM} 或 {@code null} 时自动规范化为 {@link LogLevel#INFO}。</p>
     *
     * @param level   日志级别
     * @param message 日志消息，为 {@code null} 时忽略
     */
    public void log(LogLevel level, String message) {
        if (message == null) {
            return;
        }
        LogLevel effective = (level == null || level == LogLevel.SYSTEM) ? LogLevel.INFO : level;
        logConsumer.accept(effective, message);
    }

    /**
     * 供宿主日志桥接器（如 Logback MDC 桥接）写入已由宿主 SLF4J 输出的业务日志。
     *
     * <p>仅写入持久化结构化日志通道（供控制台 SSE 实时查看），不会再次镜像回宿主 SLF4J，
     * 防止双向桥接产生重复输出或递归回环。</p>
     *
     * @param level   日志级别
     * @param message 日志消息，为 {@code null} 时忽略
     */
    public void appendExternalLog(LogLevel level, String message) {
        if (message == null) {
            return;
        }
        LogLevel effective = (level == null || level == LogLevel.SYSTEM) ? LogLevel.INFO : level;
        externalLogConsumer.accept(effective, message);
    }

    private final class ContextJobLogger implements JobLogger {

        @Override
        public void info(String message) {
            JobContext.this.log(LogLevel.INFO, message);
        }

        @Override
        public void info(String format, Object... args) {
            JobContext.this.log(LogLevel.INFO, formatMessage(format, args));
        }

        @Override
        public void warn(String message) {
            JobContext.this.log(LogLevel.WARN, message);
        }

        @Override
        public void warn(String format, Object... args) {
            JobContext.this.log(LogLevel.WARN, formatMessage(format, args));
        }

        @Override
        public void error(String message) {
            JobContext.this.log(LogLevel.ERROR, message);
        }

        @Override
        public void error(String message, Throwable throwable) {
            if (message == null && throwable == null) {
                return;
            }
            if (throwable == null) {
                JobContext.this.log(LogLevel.ERROR, message);
                return;
            }
            String stack = formatThrowable(throwable);
            String combined = message == null ? stack : message + "\n" + stack;
            JobContext.this.log(LogLevel.ERROR, combined);
        }

        @Override
        public void error(String format, Object... args) {
            JobContext.this.log(LogLevel.ERROR, formatMessage(format, args));
        }

        @Override
        public void log(LogLevel level, String message) {
            JobContext.this.log(level, message);
        }
    }

    private static String formatMessage(String format, Object[] args) {
        if (format == null) {
            if (args != null && args.length > 0 && args[args.length - 1] instanceof Throwable trailing) {
                return formatThrowable(trailing);
            }
            return null;
        }
        if (args == null || args.length == 0) {
            return format;
        }
        StringBuilder sb = new StringBuilder(format.length() + 32);
        int argIndex = 0;
        int len = format.length();
        int i = 0;
        while (i < len) {
            char c = format.charAt(i);
            if (c == '\\' && i + 2 < len && format.charAt(i + 1) == '{' && format.charAt(i + 2) == '}') {
                sb.append("{}");
                i += 3;
            } else if (c == '\\' && i + 3 < len && format.charAt(i + 1) == '\\'
                    && format.charAt(i + 2) == '{' && format.charAt(i + 3) == '}' && argIndex < args.length) {
                sb.append('\\').append(args[argIndex++]);
                i += 4;
            } else if (c == '{' && i + 1 < len && format.charAt(i + 1) == '}' && argIndex < args.length) {
                sb.append(args[argIndex++]);
                i += 2;
            } else {
                sb.append(c);
                i++;
            }
        }
        // 末尾存在未被占位符消费的 Throwable 时自动追加堆栈，与 SLF4J 语义一致
        if (argIndex < args.length && args[args.length - 1] instanceof Throwable trailing) {
            sb.append('\n').append(formatThrowable(trailing));
        }
        return sb.toString();
    }

    private static String formatThrowable(Throwable throwable) {
        StringWriter sw = new StringWriter();
        throwable.printStackTrace(new PrintWriter(sw));
        return sw.toString().stripTrailing();
    }
}
