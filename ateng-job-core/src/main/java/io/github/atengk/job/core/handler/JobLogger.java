package io.github.atengk.job.core.handler;

import io.github.atengk.job.core.model.LogLevel;

/**
 * 面向 {@link JobHandler} 业务代码的结构化执行日志写入门面（经 {@link JobContext#log()} 获取）。
 *
 * <p>脱离执行器本地磁盘，支持 SLF4J 风格 {@code {}} 占位符格式化与异常堆栈附带，
 * 写入条目将由引擎自动攒批并经 {@code ExecutionTransport.appendLogs} 持久化至 {@code JobLogStore}。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobLogger {

    /**
     * 写入 {@link LogLevel#INFO} 级别日志。
     *
     * @param message 日志消息，为 {@code null} 时忽略
     */
    void info(String message);

    /**
     * 使用 {@code {}} 占位符格式化并写入 {@link LogLevel#INFO} 级别日志。
     *
     * @param format 消息模板，为 {@code null} 时忽略
     * @param args   模板替换参数（末尾若为未消费的 {@link Throwable}，自动附带异常堆栈）
     */
    void info(String format, Object... args);

    /**
     * 写入 {@link LogLevel#WARN} 级别日志。
     *
     * @param message 日志消息，为 {@code null} 时忽略
     */
    void warn(String message);

    /**
     * 使用 {@code {}} 占位符格式化并写入 {@link LogLevel#WARN} 级别日志。
     *
     * @param format 消息模板，为 {@code null} 时忽略
     * @param args   模板替换参数（末尾若为未消费的 {@link Throwable}，自动附带异常堆栈）
     */
    void warn(String format, Object... args);

    /**
     * 写入 {@link LogLevel#ERROR} 级别日志。
     *
     * @param message 日志消息，为 {@code null} 时忽略
     */
    void error(String message);

    /**
     * 写入带异常堆栈的 {@link LogLevel#ERROR} 级别日志。
     *
     * @param message   日志消息，可为 {@code null}（若 {@code throwable} 非空则仅输出异常堆栈）
     * @param throwable 关联异常，可为 {@code null}
     */
    void error(String message, Throwable throwable);

    /**
     * 使用 {@code {}} 占位符格式化并写入 {@link LogLevel#ERROR} 级别日志。
     *
     * @param format 消息模板，为 {@code null} 时忽略
     * @param args   模板替换参数（末尾若为未消费的 {@link Throwable}，自动附带异常堆栈）
     */
    void error(String format, Object... args);

    /**
     * 按指定日志级别写入结构化日志。
     *
     * @param level   日志级别，为 {@code null} 时回退 {@link LogLevel#INFO}
     * @param message 日志消息，为 {@code null} 时忽略
     */
    void log(LogLevel level, String message);
}
