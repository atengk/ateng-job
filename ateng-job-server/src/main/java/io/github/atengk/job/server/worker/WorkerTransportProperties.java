package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.model.JobResult;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code ateng-job-server} 跨库 {@code /internal/worker/*} 传输与非阻塞长轮询配置
 * （前缀 {@code ateng.job.server.worker-transport}）。
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.server.worker-transport")
public class WorkerTransportProperties {

    private boolean enabled = false;
    private Duration defaultLongPollWait = Duration.ofSeconds(20);
    private Duration maxLongPollWait = Duration.ofSeconds(30);
    private int maxActiveLongPolls = 1_000;
    private int maxDecompressedBodyBytes = 8 * 1024 * 1024;
    private Duration minLeaseDuration = Duration.ofSeconds(1);
    private Duration maxLeaseDuration = Duration.ofHours(1);
    private int maxOutputBytes = JobResult.DEFAULT_MAX_OUTPUT_BYTES;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getDefaultLongPollWait() {
        return defaultLongPollWait;
    }

    public void setDefaultLongPollWait(Duration defaultLongPollWait) {
        this.defaultLongPollWait = (defaultLongPollWait == null || defaultLongPollWait.isNegative())
                ? Duration.ofSeconds(20)
                : defaultLongPollWait;
    }

    public Duration getMaxLongPollWait() {
        return maxLongPollWait;
    }

    public void setMaxLongPollWait(Duration maxLongPollWait) {
        this.maxLongPollWait = (maxLongPollWait == null || maxLongPollWait.isNegative())
                ? Duration.ofSeconds(30)
                : maxLongPollWait;
    }

    public int getMaxActiveLongPolls() {
        return maxActiveLongPolls;
    }

    public void setMaxActiveLongPolls(int maxActiveLongPolls) {
        this.maxActiveLongPolls = maxActiveLongPolls <= 0 ? 1_000 : maxActiveLongPolls;
    }

    public int getMaxDecompressedBodyBytes() {
        return maxDecompressedBodyBytes;
    }

    public void setMaxDecompressedBodyBytes(int maxDecompressedBodyBytes) {
        this.maxDecompressedBodyBytes = maxDecompressedBodyBytes <= 0 ? 8 * 1024 * 1024 : maxDecompressedBodyBytes;
    }

    public Duration getMinLeaseDuration() {
        return minLeaseDuration;
    }

    public void setMinLeaseDuration(Duration minLeaseDuration) {
        this.minLeaseDuration = (minLeaseDuration == null || minLeaseDuration.isZero() || minLeaseDuration.isNegative())
                ? Duration.ofSeconds(1)
                : minLeaseDuration;
    }

    public Duration getMaxLeaseDuration() {
        return maxLeaseDuration;
    }

    public void setMaxLeaseDuration(Duration maxLeaseDuration) {
        this.maxLeaseDuration = (maxLeaseDuration == null || maxLeaseDuration.isZero() || maxLeaseDuration.isNegative())
                ? Duration.ofHours(1)
                : maxLeaseDuration;
    }

    public int getMaxOutputBytes() {
        return maxOutputBytes;
    }

    public void setMaxOutputBytes(int maxOutputBytes) {
        this.maxOutputBytes = maxOutputBytes <= 0 ? JobResult.DEFAULT_MAX_OUTPUT_BYTES : maxOutputBytes;
    }
}
