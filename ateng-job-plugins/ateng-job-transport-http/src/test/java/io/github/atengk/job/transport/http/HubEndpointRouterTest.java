package io.github.atengk.job.transport.http;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link HubEndpointRouter} 多中心轮询负载均衡与短熔断切流单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class HubEndpointRouterTest {

    @Test
    void parsesCommaSeparatedUrlsAndRejectsInvalidSchemes() {
        List<URI> uris = HttpPullTransportConfig.parseServerUrls(
                " http://hub1.local:8080/ , https://hub2.local:8443/prefix/ ");
        assertThat(uris).containsExactly(
                URI.create("http://hub1.local:8080"),
                URI.create("https://hub2.local:8443/prefix"));

        assertThatThrownBy(() -> HttpPullTransportConfig.parseServerUrls("  ,  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HttpPullTransportConfig.parseServerUrls("ftp://hub1.local:21"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roundRobinsOpensShortCircuitAndRecoversAfterOpenDuration() {
        URI hub1 = URI.create("http://127.0.0.1:18081");
        URI hub2 = URI.create("http://127.0.0.1:18082");
        AtomicLong fakeNanos = new AtomicLong(1_000_000L);
        HubEndpointRouter router = new HubEndpointRouter(
                List.of(hub1, hub2), 2, Duration.ofSeconds(5), fakeNanos::get);

        // 1. 正常状态按轮询交替作为首选节点
        assertThat(router.selectCandidates()).containsExactly(hub1, hub2);
        assertThat(router.selectCandidates()).containsExactly(hub2, hub1);

        // 2. hub1 连续失败 2 次打开短熔断，仅路由至健康 hub2
        router.recordFailure(hub1);
        assertThat(router.isCircuitOpen(hub1)).isFalse();
        router.recordFailure(hub1);
        assertThat(router.isCircuitOpen(hub1)).isTrue();
        assertThat(router.selectCandidates()).containsExactly(hub2);
        assertThat(router.selectCandidates()).containsExactly(hub2);

        // 3. 当全部中心均打开熔断时自动回退半开探活，绝不锁死
        router.recordFailure(hub2);
        router.recordFailure(hub2);
        assertThat(router.isCircuitOpen(hub2)).isTrue();
        assertThat(router.selectCandidates()).hasSize(2);

        // 4. 超过短熔断时间窗后自动恢复候选资格，成功后清零失败计数
        fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(6));
        assertThat(router.isCircuitOpen(hub1)).isFalse();
        assertThat(router.isCircuitOpen(hub2)).isFalse();
        router.recordSuccess(hub1);
        assertThat(router.selectCandidates()).hasSize(2);
    }
}
