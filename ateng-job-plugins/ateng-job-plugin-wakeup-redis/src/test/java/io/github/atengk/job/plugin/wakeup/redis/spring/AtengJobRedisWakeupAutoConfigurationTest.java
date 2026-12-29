package io.github.atengk.job.plugin.wakeup.redis.spring;

import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.plugin.wakeup.redis.RedisScheduleWakeupNotifier;
import io.github.atengk.job.plugin.wakeup.redis.RedisWakeupConfig;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.resource.DefaultClientResources;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisSocketConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisStaticMasterReplicaConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AtengJobRedisWakeupAutoConfiguration} 条件装配、总开关联动、优先级覆盖、
 * 全形态宿主 {@link LettuceConnectionFactory} 复用、多工厂冲突降级、无 Spring Data Redis 类路径隔离与容错启动测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class AtengJobRedisWakeupAutoConfigurationTest {

    private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtengJobRedisWakeupAutoConfiguration.class,
                    AtengJobAutoConfiguration.class))
            .withUserConfiguration(TestDataSourceConfig.class)
            .withPropertyValues(
                    "ateng.job.console.enabled=false",
                    "ateng.job.scheduler.enabled=false",
                    "ateng.job.worker.enabled=false");

    @Test
    void staysDisabledByDefaultOrWhenGlobalAtengJobDisabled() {
        baseRunner.run(context -> {
            assertThat(context).hasSingleBean(ScheduleWakeupNotifier.class);
            assertThat(context.getBean(ScheduleWakeupNotifier.class))
                    .isInstanceOf(InMemoryScheduleWakeupNotifier.class);
            assertThat(context).doesNotHaveBean(RedisScheduleWakeupNotifier.class);
        });

        // 全局总开关 ateng.job.enabled=false 时 Redis 插件亦必须关闭
        baseRunner.withPropertyValues(
                "ateng.job.enabled=false",
                "ateng.job.wakeup.redis.enabled=true"
        ).run(context -> {
            assertThat(context).doesNotHaveBean(RedisScheduleWakeupNotifier.class);
            assertThat(context).doesNotHaveBean(ScheduleWakeupNotifier.class);
        });
    }

    @Test
    void registersRedisWakeupWithIndependentUriSentinelAndClusterAndStartsGracefullyWhenUnreachable() {
        // 1. 独立 URI 模式（保留 URI ?timeout=5s 不被默认值覆写）
        baseRunner.withPropertyValues(
                "ateng.job.wakeup.redis.enabled=true",
                "ateng.job.wakeup.redis.uri=redis://127.0.0.1:16399/3?timeout=5s",
                "ateng.job.wakeup.redis.channel-prefix=myapp:wakeup:",
                "ateng.job.wakeup.redis.sharded-pub-sub=true",
                "ateng.job.wakeup.redis.connect-timeout=200ms",
                "ateng.job.wakeup.redis.initial-reconnect-backoff=50ms",
                "ateng.job.wakeup.redis.max-reconnect-backoff=200ms"
        ).run(context -> {
            assertThat(context).hasSingleBean(ScheduleWakeupNotifier.class);
            assertThat(context).hasSingleBean(RedisScheduleWakeupNotifier.class);
            RedisScheduleWakeupNotifier notifier = context.getBean(RedisScheduleWakeupNotifier.class);
            RedisWakeupConfig config = notifier.config();
            assertThat(config.channelPrefix()).isEqualTo("myapp:wakeup:");
            assertThat(config.shardedPubSub()).isTrue();
            RedisURI uri = config.toRedisUris().get(0);
            assertThat(uri.getHost()).isEqualTo("127.0.0.1");
            assertThat(uri.getPort()).isEqualTo(16399);
            assertThat(uri.getDatabase()).isEqualTo(3);
            assertThat(uri.getTimeout()).isEqualTo(Duration.ofSeconds(5));
            notifier.notifyDue("orders");
        });

        // 2. 独立 SENTINEL 配置绑定
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.mode=SENTINEL",
                        "ateng.job.wakeup.redis.sentinel-master=ind-master",
                        "ateng.job.wakeup.redis.nodes[0]=127.0.0.1:26399",
                        "ateng.job.wakeup.redis.database=2",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisWakeupConfig cfg = context.getBean(RedisScheduleWakeupNotifier.class).config();
                    assertThat(cfg.topologyMode()).isEqualTo(RedisWakeupConfig.TopologyMode.SENTINEL);
                    assertThat(cfg.sentinelMasterId()).isEqualTo("ind-master");
                    assertThat(cfg.database()).isEqualTo(2);
                });

        // 3. 独立 CLUSTER 配置绑定
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.mode=CLUSTER",
                        "ateng.job.wakeup.redis.sharded-pub-sub=true",
                        "ateng.job.wakeup.redis.nodes[0]=127.0.0.1:17001",
                        "ateng.job.wakeup.redis.nodes[1]=127.0.0.1:17002",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisWakeupConfig cfg = context.getBean(RedisScheduleWakeupNotifier.class).config();
                    assertThat(cfg.topologyMode()).isEqualTo(RedisWakeupConfig.TopologyMode.CLUSTER);
                    assertThat(cfg.shardedPubSub()).isTrue();
                    assertThat(cfg.nodes()).containsExactly("127.0.0.1:17001", "127.0.0.1:17002");
                });
    }

    @Test
    void reusesHostStandaloneLettuceConnectionFactoryAndPreservesSharedClientResourcesOnClose() throws Exception {
        DefaultClientResources sharedResources = DefaultClientResources.create();
        try {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                    .withBean(LettuceConnectionFactory.class, () -> {
                        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration("10.10.0.9", 6389);
                        standalone.setDatabase(5);
                        standalone.setUsername("host-user");
                        standalone.setPassword("host-pass");
                        LettuceClientConfiguration clientCfg = LettuceClientConfiguration.builder()
                                .clientResources(sharedResources)
                                .useSsl()
                                .startTls()
                                .and()
                                .build();
                        return new LettuceConnectionFactory(standalone, clientCfg);
                    })
                    .withPropertyValues(
                            "ateng.job.wakeup.redis.enabled=true",
                            "ateng.job.wakeup.redis.channel-prefix=host-reuse:",
                            "ateng.job.wakeup.redis.connect-timeout=150ms",
                            "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                    )
                    .run(context -> {
                        RedisScheduleWakeupNotifier notifier = context.getBean(RedisScheduleWakeupNotifier.class);
                        RedisWakeupConfig config = notifier.config();
                        assertThat(config.topologyMode()).isEqualTo(RedisWakeupConfig.TopologyMode.STANDALONE);
                        assertThat(config.channelPrefix()).isEqualTo("host-reuse:");
                        RedisURI uri = config.toRedisUris().get(0);
                        assertThat(uri.getHost()).isEqualTo("10.10.0.9");
                        assertThat(uri.getPort()).isEqualTo(6389);
                        assertThat(uri.getDatabase()).isEqualTo(5);
                        assertThat(uri.isSsl()).isTrue();
                        assertThat(uri.isStartTls()).isTrue();
                        assertThat(uri.getVerifyMode()).isEqualTo(SslVerifyMode.FULL);
                        RedisCredentials creds = ((RedisCredentialsProvider.ImmediateRedisCredentialsProvider)
                                uri.getCredentialsProvider()).resolveCredentialsNow();
                        assertThat(creds.getUsername()).isEqualTo("host-user");
                    });

            assertThat(sharedResources.eventExecutorGroup().isShuttingDown()).isFalse();
            assertThat(sharedResources.eventExecutorGroup().isTerminated()).isFalse();
        } finally {
            sharedResources.shutdown(0, 100, java.util.concurrent.TimeUnit.MILLISECONDS).get();
        }
    }

    @Test
    void extractsHostUriConstructedStaticMasterReplicaAndSkipsUnsupportedSocketConfigSafely() {
        // 1. 宿主通过 LettuceConnectionFactory.createRedisConfiguration(uri) 构造：绝不误回退 localhost:6379
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withBean(LettuceConnectionFactory.class, () -> {
                    RedisConfiguration uriConfig = LettuceConnectionFactory.createRedisConfiguration(
                            "redis://uri-user:uri-secret@10.20.0.5:6388/6");
                    return new LettuceConnectionFactory(uriConfig);
                })
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisURI uri = context.getBean(RedisScheduleWakeupNotifier.class).config().toRedisUris().get(0);
                    assertThat(uri.getHost()).isEqualTo("10.20.0.5");
                    assertThat(uri.getPort()).isEqualTo(6388);
                    assertThat(uri.getDatabase()).isEqualTo(6);
                    RedisCredentials creds = ((RedisCredentialsProvider.ImmediateRedisCredentialsProvider)
                            uri.getCredentialsProvider()).resolveCredentialsNow();
                    assertThat(creds.getUsername()).isEqualTo("uri-user");
                    assertThat(new String(creds.getPassword())).isEqualTo("uri-secret");
                });

        // 2. 宿主使用 RedisStaticMasterReplicaConfiguration：精准提取主节点而非误连 localhost:6379
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withBean(LettuceConnectionFactory.class, () -> {
                    RedisStaticMasterReplicaConfiguration mr = new RedisStaticMasterReplicaConfiguration("10.30.0.1", 6381);
                    mr.addNode("10.30.0.2", 6382);
                    mr.setDatabase(2);
                    mr.setPassword("mr-pass");
                    return new LettuceConnectionFactory(mr);
                })
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisURI uri = context.getBean(RedisScheduleWakeupNotifier.class).config().toRedisUris().get(0);
                    assertThat(uri.getHost()).isEqualTo("10.30.0.1");
                    assertThat(uri.getPort()).isEqualTo(6381);
                    assertThat(uri.getDatabase()).isEqualTo(2);
                });

        // 3. 宿主使用 Unix Domain Socket（RedisSocketConfiguration）：跳过复用安全回退（不抛异常）
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withBean(LettuceConnectionFactory.class, () ->
                        new LettuceConnectionFactory(new RedisSocketConfiguration("/tmp/redis.sock")))
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RedisScheduleWakeupNotifier.class);
                });
    }

    @Test
    void handlesMultipleHostLettuceFactoriesWithOrWithoutPrimaryGracefully() {
        // 1. 多工厂且无 @Primary：不抛 NoUniqueBeanDefinitionException 阻断启动，安全回退独立配置
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withUserConfiguration(TwoNonPrimaryFactoriesConfig.class)
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RedisScheduleWakeupNotifier.class);
                });

        // 2. 多工厂且含 @Primary：精准复用 @Primary 宿主工厂
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withUserConfiguration(TwoFactoriesWithPrimaryConfig.class)
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RedisURI uri = context.getBean(RedisScheduleWakeupNotifier.class).config().toRedisUris().get(0);
                    assertThat(uri.getHost()).isEqualTo("10.50.0.1");
                    assertThat(uri.getPort()).isEqualTo(6391);
                });
    }

    @Test
    void extractsHostSentinelAndClusterConfigurationsAccurately() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withBean(LettuceConnectionFactory.class, () -> {
                    RedisSentinelConfiguration sentinel = new RedisSentinelConfiguration()
                            .master("prod-master")
                            .sentinel("10.0.1.1", 26379)
                            .sentinel("10.0.1.2", 26379);
                    sentinel.setDatabase(4);
                    sentinel.setPassword("sentinel-data-pass");
                    sentinel.setSentinelPassword("sentinel-auth-pass");
                    return new LettuceConnectionFactory(sentinel, LettuceClientConfiguration.defaultConfiguration());
                })
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisWakeupConfig config = context.getBean(RedisScheduleWakeupNotifier.class).config();
                    assertThat(config.topologyMode()).isEqualTo(RedisWakeupConfig.TopologyMode.SENTINEL);
                    assertThat(config.sentinelMasterId()).isEqualTo("prod-master");
                    assertThat(config.database()).isEqualTo(4);
                    assertThat(config.nodes()).containsExactlyInAnyOrder("10.0.1.1:26379", "10.0.1.2:26379");
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withBean(LettuceConnectionFactory.class, () -> {
                    RedisClusterConfiguration cluster = new RedisClusterConfiguration(
                            List.of("10.0.2.1:7001", "10.0.2.2:7002"));
                    cluster.setUsername("cluster-user");
                    cluster.setPassword("cluster-pass");
                    return new LettuceConnectionFactory(cluster, LettuceClientConfiguration.defaultConfiguration());
                })
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.sharded-pub-sub=true",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisWakeupConfig config = context.getBean(RedisScheduleWakeupNotifier.class).config();
                    assertThat(config.topologyMode()).isEqualTo(RedisWakeupConfig.TopologyMode.CLUSTER);
                    assertThat(config.shardedPubSub()).isTrue();
                    assertThat(config.nodes()).containsExactlyInAnyOrder("10.0.2.1:7001", "10.0.2.2:7002");
                });
    }

    @Test
    void explicitEndpointOrDisabledReuseOverridesHostLettuceConnectionFactory() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withBean(LettuceConnectionFactory.class, () ->
                        new LettuceConnectionFactory(new RedisStandaloneConfiguration("10.99.0.1", 6379)))
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.uri=redis://127.0.0.1:16400/1",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisURI uri = context.getBean(RedisScheduleWakeupNotifier.class).config().toRedisUris().get(0);
                    assertThat(uri.getHost()).isEqualTo("127.0.0.1");
                    assertThat(uri.getPort()).isEqualTo(16400);
                    assertThat(uri.getDatabase()).isEqualTo(1);
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withBean(LettuceConnectionFactory.class, () ->
                        new LettuceConnectionFactory(new RedisStandaloneConfiguration("10.99.0.1", 6379)))
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.reuse-host-connection=false",
                        "ateng.job.wakeup.redis.nodes[0]=127.0.0.1:16402",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    RedisURI uri = context.getBean(RedisScheduleWakeupNotifier.class).config().toRedisUris().get(0);
                    assertThat(uri.getHost()).isEqualTo("127.0.0.1");
                    assertThat(uri.getPort()).isEqualTo(16402);
                });
    }

    @Test
    void worksWithoutSpringDataRedisOnClasspath() {
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("org.springframework.data.redis"))
                .withConfiguration(AutoConfigurations.of(AtengJobRedisWakeupAutoConfiguration.class))
                .withPropertyValues(
                        "ateng.job.wakeup.redis.enabled=true",
                        "ateng.job.wakeup.redis.uri=redis://127.0.0.1:16401",
                        "ateng.job.wakeup.redis.connect-timeout=150ms",
                        "ateng.job.wakeup.redis.initial-reconnect-backoff=5s"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(RedisScheduleWakeupNotifier.class);
                    assertThat(context).doesNotHaveBean(RedisWakeupHostConnectionResolver.class);
                    RedisURI uri = context.getBean(RedisScheduleWakeupNotifier.class).config().toRedisUris().get(0);
                    assertThat(uri.getPort()).isEqualTo(16401);
                });
    }

    @Test
    void backsOffWhenUserProvidesCustomScheduleWakeupNotifier() {
        ScheduleWakeupNotifier custom = new InMemoryScheduleWakeupNotifier();
        baseRunner.withBean(ScheduleWakeupNotifier.class, () -> custom)
                .withPropertyValues("ateng.job.wakeup.redis.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(ScheduleWakeupNotifier.class);
                    assertThat(context.getBean(ScheduleWakeupNotifier.class)).isSameAs(custom);
                    assertThat(context).doesNotHaveBean(RedisScheduleWakeupNotifier.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestDataSourceConfig {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:ateng_job_redis_auto_" + UUID.randomUUID().toString().replace("-", "")
                    + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TwoNonPrimaryFactoriesConfig {
        @Bean
        LettuceConnectionFactory cacheRedisFactory() {
            return new LettuceConnectionFactory(new RedisStandaloneConfiguration("10.40.0.1", 6379));
        }

        @Bean
        LettuceConnectionFactory sessionRedisFactory() {
            return new LettuceConnectionFactory(new RedisStandaloneConfiguration("10.40.0.2", 6380));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TwoFactoriesWithPrimaryConfig {
        @Bean
        @Primary
        LettuceConnectionFactory primaryRedisFactory() {
            return new LettuceConnectionFactory(new RedisStandaloneConfiguration("10.50.0.1", 6391));
        }

        @Bean
        LettuceConnectionFactory secondaryRedisFactory() {
            return new LettuceConnectionFactory(new RedisStandaloneConfiguration("10.50.0.2", 6392));
        }
    }
}
