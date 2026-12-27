package io.github.atengk.job.spring.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.spi.JobObservationListener;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 默认关闭的可选轻量 Logback MDC 桥接器。
 *
 * <p>仅在 MDC 中传递 36 字节的 {@code atengJobExecutionId} 字符串，不缓存任何大对象或重型缓冲区；
 * 通过 {@link ConcurrentHashMap} 将当前执行线程的普通 SLF4J 日志转发至对应的 {@link JobContext}。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AtengJobLogbackMdcBridge implements JobObservationListener, DisposableBean {

    private static final org.slf4j.Logger log = LoggerFactory.getLogger(AtengJobLogbackMdcBridge.class);

    public static final String MDC_EXECUTION_ID_KEY = "atengJobExecutionId";
    private static final String APPENDER_NAME = "ATENG_JOB_MDC_BRIDGE";

    private final ConcurrentHashMap<String, JobContext> activeContexts = new ConcurrentHashMap<>();
    private final Logger rootLogger;
    private final AtengJobMdcAppender appender;

    public AtengJobLogbackMdcBridge() {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (!(factory instanceof LoggerContext loggerContext)) {
            log.warn("ateng-job 检测到当前 SLF4J 绑定非 Logback（{}），Logback MDC 日志桥接已降级关闭",
                    factory == null ? "null" : factory.getClass().getName());
            this.rootLogger = null;
            this.appender = null;
            return;
        }
        this.rootLogger = loggerContext.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        this.appender = new AtengJobMdcAppender(activeContexts);
        this.appender.setName(APPENDER_NAME);
        this.appender.setContext(loggerContext);
        this.appender.start();
        this.rootLogger.addAppender(this.appender);
    }

    @Override
    public ExecutionScope beforeExecute(JobContext context) {
        if (appender == null) {
            return ExecutionScope.NOOP;
        }
        String executionId = context.executionId();
        String prev = MDC.get(MDC_EXECUTION_ID_KEY);
        activeContexts.put(executionId, context);
        MDC.put(MDC_EXECUTION_ID_KEY, executionId);
        return () -> {
            if (prev == null) {
                MDC.remove(MDC_EXECUTION_ID_KEY);
            } else {
                MDC.put(MDC_EXECUTION_ID_KEY, prev);
            }
            activeContexts.remove(executionId, context);
        };
    }

    @Override
    public void destroy() {
        if (rootLogger != null && appender != null) {
            rootLogger.detachAppender(appender);
            appender.stop();
        }
        activeContexts.clear();
    }

    /**
     * 判断指定 Logback 桥接 Appender 是否已挂载到根日志器（供自动化测试核验）。
     *
     * @return 已挂载返回 {@code true}
     */
    public static boolean isAppenderAttached() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext loggerContext)) {
            return false;
        }
        return loggerContext.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getAppender(APPENDER_NAME) != null;
    }
}
