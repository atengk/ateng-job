package io.github.atengk.job.core.clock;

/**
 * 数据库服务端当前 UTC 毫秒时间戳读取源，供 {@link DatabaseSyncedClock} 周期校准使用。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface DatabaseTimeSource {

    /**
     * 读取数据库服务端当前 UTC 纪元毫秒时间戳。
     *
     * @return 数据库 UTC 毫秒时间戳（必须 > 0）
     */
    long currentTimeMillis();
}
