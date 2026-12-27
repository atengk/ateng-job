package io.github.atengk.job.engine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 兼容 JDK 17 编译基线与 JDK 21/25 虚拟线程运行时的执行器工厂。
 *
 * <p>通过反射按需调用 {@code Executors.newVirtualThreadPerTaskExecutor()}，
 * 避免内核 bytecode 强依赖 JDK 21 API；并发槽位上限统一由外部 {@code Semaphore} 背压管控。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class VirtualThreadExecutors {

    private static final Logger log = LoggerFactory.getLogger(VirtualThreadExecutors.class);
    private static final Method IS_VIRTUAL_METHOD = resolveIsVirtualMethod();

    private VirtualThreadExecutors() {
    }

    static boolean isCurrentThreadVirtual() {
        if (IS_VIRTUAL_METHOD == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(IS_VIRTUAL_METHOD.invoke(Thread.currentThread()));
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static Method resolveIsVirtualMethod() {
        if (Runtime.version().feature() < 21) {
            return null;
        }
        try {
            return Thread.class.getMethod("isVirtual");
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    static WorkerExecutorHandle createWorkerExecutor(boolean requestVirtualThreads, String namePrefix) {
        if (requestVirtualThreads && Runtime.version().feature() >= 21) {
            try {
                Method method = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
                ExecutorService executor = (ExecutorService) method.invoke(null);
                log.info("ateng-job 执行器已启用 JDK 虚拟线程模式 (java={})", Runtime.version());
                return new WorkerExecutorHandle(executor, true);
            } catch (ReflectiveOperationException e) {
                log.warn("启用虚拟线程执行器失败，自动回退平台线程模式", e);
            }
        }

        AtomicInteger seq = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, namePrefix + "-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new WorkerExecutorHandle(Executors.newCachedThreadPool(factory), false);
    }

    record WorkerExecutorHandle(ExecutorService executor, boolean virtualThreadsActive) {
    }
}
