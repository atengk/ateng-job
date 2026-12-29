package io.github.atengk.job.plugin.wakeup.redis.spring;

import io.github.atengk.job.plugin.wakeup.redis.RedisWakeupConfig;
import io.lettuce.core.resource.ClientResources;

import java.util.Optional;

/**
 * 宿主 Redis 连接配置解析接缝。
 *
 * <p>通过接口隔离 {@code org.springframework.data.redis.*} 类符号，确保未引入 Spring Data Redis 的项目
 * 在加载 {@link AtengJobRedisWakeupAutoConfiguration} 时绝不发生 {@code NoClassDefFoundError}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
interface RedisWakeupHostConnectionResolver {

    /**
     * 解析结果：由宿主连接配置转换的 {@link RedisWakeupConfig} 与可选共享 {@link ClientResources}。
     */
    record ResolvedHostConnection(RedisWakeupConfig config, ClientResources sharedClientResources) {
    }

    /**
     * 尝试从宿主 Spring 容器中复用现有 Redis 连接配置；不可用或被属性关闭复用时返回空。
     */
    Optional<ResolvedHostConnection> resolve(AtengJobRedisWakeupProperties properties);
}
