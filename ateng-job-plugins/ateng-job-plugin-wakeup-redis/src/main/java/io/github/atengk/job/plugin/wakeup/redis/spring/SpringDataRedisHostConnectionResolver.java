package io.github.atengk.job.plugin.wakeup.redis.spring;

import io.github.atengk.job.plugin.wakeup.redis.RedisWakeupConfig;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.resource.ClientResources;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.NamedNode;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisSocketConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisStaticMasterReplicaConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 基于 Spring Data Redis {@link LettuceConnectionFactory} 的宿主连接复用适配器。
 *
 * <p>仅当类路径存在 {@code spring-data-redis} 时由条件配置类加载；完整覆盖宿主单机、
 * {@code createRedisConfiguration(uri)} 通用构造、哨兵、集群与静态主从配置，自动识别并拒绝不兼容的
 * Unix Socket 配置与无 {@code @Primary} 多工厂冲突，严禁静默误连 {@code localhost:6379}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class SpringDataRedisHostConnectionResolver implements RedisWakeupHostConnectionResolver {

    private static final Logger log = LoggerFactory.getLogger(SpringDataRedisHostConnectionResolver.class);
    private static final Field CONFIGURATION_FIELD = findConfigurationField();

    private final ObjectProvider<LettuceConnectionFactory> factoryProvider;

    SpringDataRedisHostConnectionResolver(ObjectProvider<LettuceConnectionFactory> factoryProvider) {
        this.factoryProvider = factoryProvider;
    }

    @Override
    public Optional<ResolvedHostConnection> resolve(AtengJobRedisWakeupProperties properties) {
        if (!properties.isReuseHostConnection() || properties.hasExplicitEndpoint()) {
            return Optional.empty();
        }
        LettuceConnectionFactory factory;
        try {
            factory = factoryProvider.getIfAvailable();
        } catch (NoUniqueBeanDefinitionException ex) {
            log.warn("检测到 Spring 容器存在多个 LettuceConnectionFactory Bean 且未标注 @Primary，"
                    + "已跳过宿主连接自动复用并回退至插件独立配置；如需复用请标注 @Primary 或显式配置 ateng.job.wakeup.redis.uri/nodes");
            return Optional.empty();
        }
        if (factory == null) {
            return Optional.empty();
        }

        // 1. 识别宿主实际配置形态，杜绝 getStandaloneConfiguration() 静默回退至 localhost:6379
        RedisWakeupConfig.Builder builder = RedisWakeupConfig.builder();
        if (!populateTopologyFromFactory(factory, builder)) {
            return Optional.empty();
        }

        // 2. 透传宿主 TLS（含 SslVerifyMode 与 STARTTLS）与共享 ClientResources
        LettuceClientConfiguration clientConfig = factory.getClientConfiguration();
        ClientResources sharedResources = factory.getClientResources();
        if (clientConfig != null) {
            if (properties.getSsl() == null && clientConfig.isUseSsl()) {
                builder.ssl(true);
            }
            if (clientConfig.isStartTls()) {
                builder.startTls(true);
            }
            if (properties.getVerifyPeer() == null) {
                SslVerifyMode verifyMode = clientConfig.getVerifyMode();
                if (verifyMode != null) {
                    builder.sslVerifyMode(verifyMode);
                } else {
                    builder.verifyPeer(clientConfig.isVerifyPeer());
                }
            }
            if (sharedResources == null) {
                sharedResources = clientConfig.getClientResources().orElse(null);
            }
            warnIfUnsupportedAdvancedClientOptions(clientConfig);
        }

        // 3. 应用插件侧显式覆写项与通用行为参数
        if (properties.getSsl() != null) {
            builder.ssl(properties.getSsl());
        }
        if (properties.getVerifyPeer() != null) {
            builder.verifyPeer(properties.getVerifyPeer());
        }
        if (properties.getDatabase() != null) {
            builder.database(properties.getDatabase());
        }
        properties.applyCommonBehavior(builder);

        return Optional.of(new ResolvedHostConnection(builder.build(), sharedResources));
    }

    private boolean populateTopologyFromFactory(LettuceConnectionFactory factory, RedisWakeupConfig.Builder builder) {
        if (factory.getSocketConfiguration() != null) {
            log.warn("宿主 LettuceConnectionFactory 使用 Unix Domain Socket（RedisSocketConfiguration），"
                    + "暂不支持自动复用，已回退至插件独立配置；如需使用请配置 ateng.job.wakeup.redis.uri");
            return false;
        }
        if (factory.isClusterAware() && factory.getClusterConfiguration() != null) {
            applyCluster(builder, factory.getClusterConfiguration());
            return true;
        }
        if (factory.isRedisSentinelAware() && factory.getSentinelConfiguration() != null) {
            applySentinel(builder, factory.getSentinelConfiguration());
            return true;
        }

        // 检查 LettuceConnectionFactory 内部真实 configuration（覆盖 createRedisConfiguration(uri) 与 StaticMasterReplica）
        RedisConfiguration rawConfig = readInternalConfiguration(factory);
        if (rawConfig != null) {
            if (rawConfig instanceof RedisClusterConfiguration cluster) {
                applyCluster(builder, cluster);
                return true;
            }
            if (rawConfig instanceof RedisSentinelConfiguration sentinel) {
                applySentinel(builder, sentinel);
                return true;
            }
            if (rawConfig instanceof RedisSocketConfiguration) {
                log.warn("宿主 LettuceConnectionFactory 使用 RedisSocketConfiguration，已跳过宿主复用回退至独立配置");
                return false;
            }
            if (rawConfig instanceof RedisStaticMasterReplicaConfiguration masterReplica) {
                return applyStaticMasterReplica(builder, masterReplica);
            }
            if (rawConfig instanceof RedisStandaloneConfiguration standalone) {
                applyStandalone(builder, standalone);
                return true;
            }
            if (rawConfig instanceof RedisConfiguration.WithHostAndPort hostAndPort) {
                builder.topologyMode(RedisWakeupConfig.TopologyMode.STANDALONE)
                        .nodes(List.of(formatHostPort(hostAndPort.getHostName(), hostAndPort.getPort())))
                        .database(RedisConfiguration.getDatabaseOrElse(rawConfig, () -> 0))
                        .username(RedisConfiguration.getUsernameOrElse(rawConfig, () -> null))
                        .password(extractPassword(RedisConfiguration.getPasswordOrElse(rawConfig, RedisPassword::none)));
                return true;
            }
            log.warn("宿主 LettuceConnectionFactory 使用暂不支持自动复用的配置类型 [{}]，已跳过复用避免误连 localhost:6379",
                    rawConfig.getClass().getName());
            return false;
        }

        // 传统 Standalone 构造或无参构造：安全读取 standaloneConfiguration（零过时 API）
        RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
        if (standalone == null) {
            return false;
        }
        applyStandalone(builder, standalone);
        return true;
    }

    private static boolean applyStaticMasterReplica(RedisWakeupConfig.Builder builder,
                                                    RedisStaticMasterReplicaConfiguration cfg) {
        List<RedisStandaloneConfiguration> nodes = cfg.getNodes();
        if (nodes == null || nodes.isEmpty()) {
            log.warn("宿主 RedisStaticMasterReplicaConfiguration 未配置节点，已跳过宿主复用");
            return false;
        }
        // 取静态主从列表首个节点（主节点）承接无状态 Pub/Sub
        RedisStandaloneConfiguration primary = nodes.get(0);
        String username = primary.getUsername() != null ? primary.getUsername() : cfg.getUsername();
        String password = extractPassword(primary.getPassword());
        if (password == null) {
            password = extractPassword(cfg.getPassword());
        }
        builder.topologyMode(RedisWakeupConfig.TopologyMode.STANDALONE)
                .nodes(List.of(formatHostPort(primary.getHostName(), primary.getPort())))
                .database(cfg.getDatabase())
                .username(username)
                .password(password);
        return true;
    }

    private static void warnIfUnsupportedAdvancedClientOptions(LettuceClientConfiguration clientConfig) {
        Optional<ClientOptions> options = clientConfig.getClientOptions();
        if (options.isPresent() && options.get().getSslOptions() != null
                && !options.get().getSslOptions().equals(io.lettuce.core.SslOptions.builder().build())) {
            log.warn("宿主 LettuceClientConfiguration 配置了自定义 SslOptions（如 SSL Bundle/自定义信任库），"
                    + "当前唤醒插件未透传自定义 SslOptions，如需 mTLS/私有 CA 请检查 TLS 连通性或通过独立配置调整");
        }
        if (clientConfig.getRedisCredentialsProviderFactory().isPresent()) {
            log.warn("宿主 LettuceClientConfiguration 配置了动态 RedisCredentialsProviderFactory，"
                    + "唤醒插件将仅使用静态凭据；如宿主依赖动态轮换凭据请显式配置独立连接或自定义 ScheduleWakeupNotifier Bean");
        }
    }

    private static Field findConfigurationField() {
        Field field = ReflectionUtils.findField(LettuceConnectionFactory.class, "configuration");
        if (field != null) {
            try {
                ReflectionUtils.makeAccessible(field);
                return field;
            } catch (RuntimeException ex) {
                log.debug("无法访问 LettuceConnectionFactory.configuration 字段，将回退使用公开 getter: {}", ex.getMessage());
            }
        }
        return null;
    }

    private static RedisConfiguration readInternalConfiguration(LettuceConnectionFactory factory) {
        if (CONFIGURATION_FIELD == null) {
            return null;
        }
        try {
            Object value = CONFIGURATION_FIELD.get(factory);
            return value instanceof RedisConfiguration rc ? rc : null;
        } catch (IllegalAccessException ex) {
            return null;
        }
    }

    private static void applyStandalone(RedisWakeupConfig.Builder builder, RedisStandaloneConfiguration cfg) {
        builder.topologyMode(RedisWakeupConfig.TopologyMode.STANDALONE)
                .nodes(List.of(formatHostPort(cfg.getHostName(), cfg.getPort())))
                .database(cfg.getDatabase())
                .username(cfg.getUsername())
                .password(extractPassword(cfg.getPassword()));
    }

    private static void applySentinel(RedisWakeupConfig.Builder builder, RedisSentinelConfiguration cfg) {
        NamedNode master = cfg.getMaster();
        if (master == null || master.getName() == null || master.getName().isBlank()) {
            throw new IllegalArgumentException("宿主 RedisSentinelConfiguration 缺少 master 名称");
        }
        List<String> sentinelNodes = new ArrayList<>();
        for (RedisNode node : cfg.getSentinels()) {
            int port = node.getPort() != null ? node.getPort() : RedisNode.DEFAULT_SENTINEL_PORT;
            sentinelNodes.add(formatHostPort(node.getHost(), port));
        }
        builder.topologyMode(RedisWakeupConfig.TopologyMode.SENTINEL)
                .sentinelMasterId(master.getName())
                .nodes(sentinelNodes)
                .database(cfg.getDatabase())
                .username(cfg.getUsername())
                .password(extractPassword(cfg.getPassword()))
                .sentinelUsername(cfg.getSentinelUsername())
                .sentinelPassword(extractPassword(cfg.getSentinelPassword()));
    }

    private static void applyCluster(RedisWakeupConfig.Builder builder, RedisClusterConfiguration cfg) {
        List<String> clusterNodes = new ArrayList<>();
        for (RedisNode node : cfg.getClusterNodes()) {
            int port = node.getPort() != null ? node.getPort() : RedisNode.DEFAULT_PORT;
            clusterNodes.add(formatHostPort(node.getHost(), port));
        }
        builder.topologyMode(RedisWakeupConfig.TopologyMode.CLUSTER)
                .nodes(clusterNodes)
                .username(cfg.getUsername())
                .password(extractPassword(cfg.getPassword()));
    }

    private static String extractPassword(RedisPassword password) {
        if (password == null || !password.isPresent()) {
            return null;
        }
        return new String(password.get());
    }

    private static String formatHostPort(String host, int port) {
        if (host != null && host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]:" + port;
        }
        return host + ":" + port;
    }
}
