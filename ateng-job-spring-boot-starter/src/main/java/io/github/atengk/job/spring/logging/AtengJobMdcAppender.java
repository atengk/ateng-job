package io.github.atengk.job.spring.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.LogLevel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于 {@link UnsynchronizedAppenderBase} 的零 {@code synchronized} Logback 桥接 Appender。
 *
 * <p>忽略框架内部包日志并使用轻量 {@link ThreadLocal} 重入护栏以防止刷盘期间 JDBC/连接池日志
 * 回灌放大，仅转发携带 {@link AtengJobLogbackMdcBridge#MDC_EXECUTION_ID_KEY} 的业务执行日志。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class AtengJobMdcAppender extends UnsynchronizedAppenderBase<ILoggingEvent> {

    private static final String[] IGNORED_LOGGER_PREFIXES = {
            "io.github.atengk.job.core.",
            "io.github.atengk.job.storage.",
            "io.github.atengk.job.engine.",
            "io.github.atengk.job.admin.",
            "io.github.atengk.job.spring.autoconfigure.",
            "io.github.atengk.job.spring.logging.",
            "io.github.atengk.job.spring.handler.",
            "io.github.atengk.job.spring.observability.",
            "io.github.atengk.job.spring.json.",
            "io.github.atengk.job.spring.tx."
    };

    private static final ThreadLocal<Boolean> IN_APPEND = new ThreadLocal<>();

    private final ConcurrentHashMap<String, JobContext> activeContexts;

    AtengJobMdcAppender(ConcurrentHashMap<String, JobContext> activeContexts) {
        this.activeContexts = activeContexts;
    }

    @Override
    protected void append(ILoggingEvent event) {
        if (event == null || Boolean.TRUE.equals(IN_APPEND.get())) {
            return;
        }
        String loggerName = event.getLoggerName();
        if (isIgnoredLogger(loggerName)) {
            return;
        }
        Map<String, String> mdc = event.getMDCPropertyMap();
        if (mdc == null || mdc.isEmpty()) {
            return;
        }
        String executionId = mdc.get(AtengJobLogbackMdcBridge.MDC_EXECUTION_ID_KEY);
        if (executionId == null || executionId.isEmpty()) {
            return;
        }
        JobContext context = activeContexts.get(executionId);
        if (context == null) {
            return;
        }
        IN_APPEND.set(Boolean.TRUE);
        try {
            String message = event.getFormattedMessage();
            IThrowableProxy throwable = event.getThrowableProxy();
            if (throwable != null) {
                String stack = ThrowableProxyUtil.asString(throwable);
                message = (message == null ? "" : message + "\n") + stack;
            }
            context.appendExternalLog(mapLevel(event.getLevel()), message);
        } finally {
            IN_APPEND.remove();
        }
    }

    private static boolean isIgnoredLogger(String loggerName) {
        if (loggerName == null || loggerName.isEmpty()) {
            return false;
        }
        for (String prefix : IGNORED_LOGGER_PREFIXES) {
            if (loggerName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static LogLevel mapLevel(Level level) {
        if (level == null) {
            return LogLevel.INFO;
        }
        if (level.isGreaterOrEqual(Level.ERROR)) {
            return LogLevel.ERROR;
        }
        if (level.isGreaterOrEqual(Level.WARN)) {
            return LogLevel.WARN;
        }
        return LogLevel.INFO;
    }
}
