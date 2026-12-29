package io.github.atengk.job.plugin.wakeup.redis;

import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslVerifyMode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RedisWakeupConfig} 配置校验、拓扑 URI 组装、频道编解码、凭据合并与全路径脱敏单元测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RedisWakeupConfigTest {

    @Test
    void buildsStandaloneConfigFromUriAndMasksCredentialsInToString() {
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .uri("rediss://alice:s3cr3t-pass@redis.internal:6380/2")
                .channelPrefix("custom:wakeup:")
                .shardedPubSub(true)
                .commandTimeout(Duration.ofSeconds(3))
                .build();

        assertThat(config.topologyMode()).isEqualTo(RedisWakeupConfig.TopologyMode.STANDALONE);
        assertThat(config.channelPrefix()).isEqualTo("custom:wakeup:");
        assertThat(config.shardedPubSub()).isTrue();
        assertThat(config.channelFor("orders")).isEqualTo("custom:wakeup:orders");
        assertThat(config.extractWorkerGroup("custom:wakeup:orders")).contains("orders");
        assertThat(config.extractWorkerGroup("other:prefix:orders")).isEmpty();

        List<RedisURI> uris = config.toRedisUris();
        assertThat(uris).hasSize(1);
        RedisURI uri = uris.get(0);
        assertThat(uri.getHost()).isEqualTo("redis.internal");
        assertThat(uri.getPort()).isEqualTo(6380);
        assertThat(uri.getDatabase()).isEqualTo(2);
        assertThat(uri.isSsl()).isTrue();
        assertThat(uri.getTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(config.toString()).doesNotContain("s3cr3t-pass");
    }

    @Test
    void masksUppercaseSchemesSpecialCharPasswordsSocketUriAndInvalidUriExceptions() {
        // 1. 大写 scheme、redis-tls、redis-socket、含 @ 密码均严格脱敏
        assertThat(RedisWakeupConfig.maskUri("REDISS://alice:s3cr3t@redis.internal:6380/1"))
                .isEqualTo("REDISS://***@redis.internal:6380/1");
        assertThat(RedisWakeupConfig.maskUri("redis-tls://bob:p@ssword@host:6380?timeout=5s"))
                .isEqualTo("redis-tls://***@host:6380?timeout=5s");
        assertThat(RedisWakeupConfig.maskUri("redis-socket://topsecret@/tmp/redis.sock"))
                .isEqualTo("redis-socket://***@/tmp/redis.sock");
        assertThat(RedisWakeupConfig.maskUri("REDIS-SENTINEL://user:p@ss/word@10.0.0.1:26379?sentinelMasterId=m"))
                .isEqualTo("REDIS-SENTINEL://***@10.0.0.1:26379?sentinelMasterId=m");

        // 2. 非法 URI 解析异常绝不回显明文密码（非法空格语法与非法 Scheme 均脱敏）
        assertThatThrownBy(() -> RedisWakeupConfig.builder()
                .uri("redis://alice:never-leak-this@bad host:6379")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("never-leak-this")
                .hasMessageContaining("***@");
        assertThatThrownBy(() -> RedisWakeupConfig.builder()
                .uri("http://alice:never-leak-scheme@127.0.0.1:6379")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("never-leak-scheme")
                .hasMessageContaining("***@");
    }

    @Test
    void preservesUriTimeoutWhenNotExplicitlyOverriddenAndMergesSingleSideCredentials() {
        // 未显式调用 commandTimeout() 时保留 URI 自带的 ?timeout=5s，且仅覆盖密码保留原用户名
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .uri("redis://alice:old-pass@127.0.0.1:6379/1?timeout=5s")
                .password("new-pass")
                .sslVerifyMode(SslVerifyMode.CA)
                .startTls(true)
                .build();

        RedisURI uri = config.toRedisUris().get(0);
        assertThat(uri.getTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(uri.getVerifyMode()).isEqualTo(SslVerifyMode.CA);
        assertThat(uri.isStartTls()).isTrue();
        RedisCredentials creds = ((RedisCredentialsProvider.ImmediateRedisCredentialsProvider) uri.getCredentialsProvider())
                .resolveCredentialsNow();
        assertThat(creds.getUsername()).isEqualTo("alice");
        assertThat(new String(creds.getPassword())).isEqualTo("new-pass");

        // 仅设置 username 不设 password 时不向 Redis 发送空串密码
        RedisWakeupConfig userOnly = RedisWakeupConfig.builder()
                .nodes(List.of("127.0.0.1:6379"))
                .username("acl-only")
                .build();
        RedisCredentials userOnlyCreds = ((RedisCredentialsProvider.ImmediateRedisCredentialsProvider)
                userOnly.toRedisUris().get(0).getCredentialsProvider()).resolveCredentialsNow();
        assertThat(userOnlyCreds.getUsername()).isEqualTo("acl-only");
        assertThat(userOnlyCreds.hasPassword()).isFalse();
    }

    @Test
    void buildsSentinelConfigWithMasterSentinelsAndAppliesSentinelCredentialsOnSentinelUri() {
        // 1. 节点列表模式
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .topologyMode(RedisWakeupConfig.TopologyMode.SENTINEL)
                .sentinelMasterId("mymaster")
                .nodes(List.of("10.0.0.1:26379", "10.0.0.2:26379"))
                .username("job-user")
                .password("top-secret-db")
                .sentinelUsername("sentinel-user")
                .sentinelPassword("top-secret-sentinel")
                .database(3)
                .build();

        List<RedisURI> uris = config.toRedisUris();
        assertThat(uris).hasSize(1);
        RedisURI sentinelUri = uris.get(0);
        assertThat(sentinelUri.getSentinelMasterId()).isEqualTo("mymaster");
        assertThat(sentinelUri.getDatabase()).isEqualTo(3);
        assertThat(sentinelUri.getSentinels()).hasSize(2);
        assertThat(sentinelUri.getSentinels().get(0).getHost()).isEqualTo("10.0.0.1");
        assertThat(sentinelUri.getSentinels().get(0).getPort()).isEqualTo(26379);
        assertThat(config.toString())
                .doesNotContain("top-secret-db")
                .doesNotContain("top-secret-sentinel");

        // 2. redis-sentinel:// URI 模式（即便在默认 STANDALONE 下）同样正确透传 sentinel 认证与 masterId
        RedisWakeupConfig fromSentinelUri = RedisWakeupConfig.builder()
                .uri("redis-sentinel://10.0.0.1:26379,10.0.0.2:26379/2?sentinelMasterId=prod-master")
                .sentinelUsername("s-user")
                .sentinelPassword("s-pass")
                .build();
        RedisURI parsedSentinel = fromSentinelUri.toRedisUris().get(0);
        assertThat(parsedSentinel.getSentinelMasterId()).isEqualTo("prod-master");
        assertThat(parsedSentinel.getSentinels()).hasSize(2);
        RedisCredentials sentinelCreds = ((RedisCredentialsProvider.ImmediateRedisCredentialsProvider)
                parsedSentinel.getSentinels().get(0).getCredentialsProvider()).resolveCredentialsNow();
        assertThat(sentinelCreds.getUsername()).isEqualTo("s-user");
        assertThat(new String(sentinelCreds.getPassword())).isEqualTo("s-pass");
    }

    @Test
    void buildsClusterConfigWithMultipleSeedNodesAndIpv6Support() {
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .topologyMode(RedisWakeupConfig.TopologyMode.CLUSTER)
                .nodes(List.of("10.0.0.11:7001", "[::1]:7002", "redis-3.internal"))
                .password("cluster-secret")
                .ssl(true)
                .verifyPeer(false)
                .build();

        List<RedisURI> uris = config.toRedisUris();
        assertThat(uris).hasSize(3);
        assertThat(uris.get(0).getHost()).isEqualTo("10.0.0.11");
        assertThat(uris.get(0).getPort()).isEqualTo(7001);
        assertThat(uris.get(1).getHost()).isEqualTo("::1");
        assertThat(uris.get(1).getPort()).isEqualTo(7002);
        assertThat(uris.get(2).getHost()).isEqualTo("redis-3.internal");
        assertThat(uris.get(2).getPort()).isEqualTo(RedisURI.DEFAULT_REDIS_PORT);
        assertThat(uris).allMatch(RedisURI::isSsl);
        assertThat(uris).allMatch(u -> !u.isVerifyPeer());
    }

    @Test
    void rejectsInvalidPrefixBackoffSchemeInNodesAndIncompleteTopology() {
        assertThatThrownBy(() -> RedisWakeupConfig.builder().channelPrefix("has space:").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RedisWakeupConfig.builder()
                .nodes(List.of("redis://user:secret-node@127.0.0.1:6379"))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret-node");
        assertThatThrownBy(() -> RedisWakeupConfig.builder()
                .initialReconnectBackoff(Duration.ofSeconds(10))
                .maxReconnectBackoff(Duration.ofSeconds(2))
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RedisWakeupConfig.builder()
                .topologyMode(RedisWakeupConfig.TopologyMode.SENTINEL)
                .nodes(List.of("127.0.0.1:26379"))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sentinelMasterId");
        assertThatThrownBy(() -> RedisWakeupConfig.builder()
                .topologyMode(RedisWakeupConfig.TopologyMode.CLUSTER)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nodes");
    }
}
