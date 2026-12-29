package io.github.atengk.job.worker.spring.autoconfigure;

import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.worker.spring.handler.WorkerJobHandlerRegistrar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 托管零 DB 跨库 Worker 启动与优雅停机顺序的 Spring {@link SmartLifecycle} 协调器。
 *
 * <p>启动顺序：① 扫描容器内 {@code JobHandler} Bean 与 {@code @AtengJob} 方法并注册至纯远程
 * {@link JobEngine} → ② 启动 {@link JobEngine}（自动经 {@code HttpPullTransport} 上报元数据与
 * victools DTO Schema 按 DB-Wins 建档，开启长轮询与心跳）→ ③ 输出启动诊断摘要。
 * 停机时严格先关闭 {@link JobEngine}（排空在途任务并主动注销 {@code WorkerNode}），
 * 再按逆序关闭 {@link ExecutionTransport} 与 {@link ScheduleWakeupNotifier}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class AtengJobWorkerLifecycle implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AtengJobWorkerLifecycle.class);

    private final WorkerJobHandlerRegistrar handlerRegistrar;
    private final JobEngine jobEngine;
    private final ExecutionTransport executionTransport;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final AtengJobWorkerStartupDiagnosticReporter diagnosticReporter;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean handlersRegistered = new AtomicBoolean(false);

    public AtengJobWorkerLifecycle(WorkerJobHandlerRegistrar handlerRegistrar,
                                   JobEngine jobEngine,
                                   ExecutionTransport executionTransport,
                                   ScheduleWakeupNotifier wakeupNotifier,
                                   AtengJobWorkerStartupDiagnosticReporter diagnosticReporter) {
        this.handlerRegistrar = handlerRegistrar;
        this.jobEngine = jobEngine;
        this.executionTransport = Objects.requireNonNull(executionTransport, "executionTransport 不能为空");
        this.wakeupNotifier = wakeupNotifier;
        this.diagnosticReporter = diagnosticReporter;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        boolean engineStarted = false;
        boolean registeredThisRun = false;
        try {
            if (jobEngine != null) {
                if (handlerRegistrar != null && handlersRegistered.compareAndSet(false, true)) {
                    registeredThisRun = true;
                    handlerRegistrar.registerAll(jobEngine);
                }
                jobEngine.start();
                engineStarted = true;
            }
            if (diagnosticReporter != null) {
                diagnosticReporter.report(jobEngine);
            }
        } catch (Throwable ex) {
            if (engineStarted) {
                closeQuietly(jobEngine, "JobEngine");
            }
            if (registeredThisRun) {
                handlersRegistered.set(false);
            }
            running.set(false);
            throw ex;
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        try {
            if (jobEngine != null) {
                jobEngine.close();
            }
        } finally {
            try {
                if (executionTransport instanceof AutoCloseable closeable) {
                    closeQuietly(closeable, "ExecutionTransport");
                }
            } finally {
                if (wakeupNotifier instanceof AutoCloseable closeable) {
                    closeQuietly(closeable, "ScheduleWakeupNotifier");
                }
            }
        }
    }

    private static void closeQuietly(AutoCloseable closeable, String name) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ex) {
            log.warn("关闭远程 Worker 组件 {} 异常，已忽略", name, ex);
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE - 1000;
    }
}
