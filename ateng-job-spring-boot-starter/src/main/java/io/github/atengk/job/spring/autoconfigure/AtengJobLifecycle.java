package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.core.clock.DatabaseSyncedClock;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.spring.handler.AtengJobHandlerRegistrar;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 托管 {@code ateng-job} 启动与优雅停机顺序的 Spring {@link SmartLifecycle} 协调器。
 *
 * <p>启动顺序：① 幂等表结构迁移（受 {@code auto-migrate} 控制）→ ② 若启用
 * {@link DatabaseSyncedClock} 则启动后台周期校准线程 → ③ 仅在启用执行或调度角色时
 * 扫描注册容器内 {@code JobHandler} Bean 与 {@code @AtengJob} 方法 → ④ 启动 {@link JobEngine}。
 * 任意启动步骤失败均按逆序回滚已启资源并复位状态；停机时依次关闭 {@link JobEngine}、
 * 时钟校准线程与实现 {@link AutoCloseable} 的唤醒通道。
 * 使用 {@code DEFAULT_PHASE - 1000} 确保早于 Web 容器接收流量前完成就绪，并在停机时晚于 Web 请求排空关闭。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AtengJobLifecycle implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AtengJobLifecycle.class);

    private final JdbcSchemaMigrator schemaMigrator;
    private final AtengJobHandlerRegistrar handlerRegistrar;
    private final JobEngine jobEngine;
    private final Clock clock;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final AtengJobStartupDiagnosticReporter diagnosticReporter;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean handlersRegistered = new AtomicBoolean(false);

    public AtengJobLifecycle(JdbcSchemaMigrator schemaMigrator,
                             AtengJobHandlerRegistrar handlerRegistrar,
                             JobEngine jobEngine,
                             Clock clock,
                             ScheduleWakeupNotifier wakeupNotifier) {
        this(schemaMigrator, handlerRegistrar, jobEngine, clock, wakeupNotifier, null);
    }

    AtengJobLifecycle(JdbcSchemaMigrator schemaMigrator,
                      AtengJobHandlerRegistrar handlerRegistrar,
                      JobEngine jobEngine,
                      Clock clock,
                      ScheduleWakeupNotifier wakeupNotifier,
                      AtengJobStartupDiagnosticReporter diagnosticReporter) {
        this.schemaMigrator = Objects.requireNonNull(schemaMigrator, "schemaMigrator 不能为空");
        this.handlerRegistrar = Objects.requireNonNull(handlerRegistrar, "handlerRegistrar 不能为空");
        this.jobEngine = Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.wakeupNotifier = wakeupNotifier;
        this.diagnosticReporter = diagnosticReporter;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        boolean clockStarted = false;
        boolean engineStarted = false;
        boolean registeredThisRun = false;
        try {
            schemaMigrator.migrate();
            if (clock instanceof DatabaseSyncedClock dbClock) {
                dbClock.start();
                clockStarted = true;
            }
            // 纯控制台节点跳过本地处理器扫描与建档，避免无谓写库与孤儿定义告警
            if ((jobEngine.config().workerEnabled() || jobEngine.config().schedulerEnabled())
                    && handlersRegistered.compareAndSet(false, true)) {
                registeredThisRun = true;
                handlerRegistrar.registerAll(jobEngine);
            }
            jobEngine.start();
            engineStarted = true;
            if (diagnosticReporter != null) {
                diagnosticReporter.report(jobEngine);
            }
        } catch (Throwable ex) {
            if (engineStarted) {
                closeEngineQuietly();
            }
            if (registeredThisRun) {
                handlersRegistered.set(false);
            }
            if (clockStarted && clock instanceof DatabaseSyncedClock dbClock) {
                dbClock.close();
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
            jobEngine.close();
        } finally {
            try {
                if (clock instanceof DatabaseSyncedClock dbClock) {
                    dbClock.close();
                }
            } finally {
                if (wakeupNotifier instanceof AutoCloseable closeable) {
                    try {
                        closeable.close();
                    } catch (Exception e) {
                        log.warn("关闭 ScheduleWakeupNotifier 异常，已忽略", e);
                    }
                }
            }
        }
    }

    private void closeEngineQuietly() {
        try {
            jobEngine.close();
        } catch (Exception e) {
            log.warn("启动回滚阶段关闭 JobEngine 异常，已忽略", e);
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
