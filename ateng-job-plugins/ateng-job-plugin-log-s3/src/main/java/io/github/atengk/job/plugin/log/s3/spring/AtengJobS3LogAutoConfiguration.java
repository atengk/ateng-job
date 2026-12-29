package io.github.atengk.job.plugin.log.s3.spring;

import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.plugin.log.s3.S3ArchivingRetentionStore;
import io.github.atengk.job.plugin.log.s3.S3JobLogStore;
import io.github.atengk.job.plugin.log.s3.S3LogStoreConfig;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * 接缝三 S3 / MinIO 纯 JDK 零 SDK 热缓冷归日志存储插件 Spring Boot 自动装配入口。
 *
 * <p>严格在 {@code AtengJobAutoConfiguration} 之前注册 {@link S3JobLogStore} 与 {@link S3ArchivingRetentionStore}，
 * 仅在存在 {@link DataSource}、全局 {@code ateng.job.enabled=true} 且显式开启 {@code ateng.job.log.s3.enabled=true} 时生效；
 * 通过 {@link ObjectProvider} 懒解析 {@link ConnectionProvider}/{@link SqlDialect}/{@link Clock}，
 * 零循环依赖并自动挂载终态异步归档旁路监听与周期 Retention 宕机兜底补归。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        beforeName = "io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration"
)
@ConditionalOnClass({JobLogStore.class, JdbcJobLogStore.class})
@ConditionalOnBean(DataSource.class)
@ConditionalOnProperty(prefix = "ateng.job", name = "enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(prefix = "ateng.job.log.s3", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(AtengJobS3LogProperties.class)
public class AtengJobS3LogAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AtengJobS3LogAutoConfiguration.class);

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(JobLogStore.class)
    public S3JobLogStore atengJobS3JobLogStore(
            AtengJobS3LogProperties properties,
            ObjectProvider<ConnectionProvider> connectionProviderProvider,
            ObjectProvider<SqlDialect> sqlDialectProvider,
            ObjectProvider<Clock> clockProvider) {
        S3LogStoreConfig config = properties.toConfig();
        log.info("已启用 ateng-job S3/MinIO 热缓冷归日志存储插件 [endpoint={}, bucket={}, region={}, style={}, asyncArchive={}, segmentThreshold={}]",
                config.sanitizedEndpoint(), config.bucket(), config.region(), config.addressingStyle(),
                config.asyncArchiveEnabled(), config.segmentArchiveThreshold());
        return new S3JobLogStore(
                config,
                connectionProviderProvider::getObject,
                sqlDialectProvider::getIfAvailable,
                clockProvider::getIfAvailable
        );
    }

    @Bean
    @ConditionalOnBean(S3JobLogStore.class)
    @ConditionalOnMissingBean(RetentionStore.class)
    public RetentionStore atengJobS3ArchivingRetentionStore(
            S3JobLogStore s3JobLogStore,
            ObjectProvider<ConnectionProvider> connectionProviderProvider,
            ObjectProvider<SqlDialect> sqlDialectProvider) {
        return new S3ArchivingRetentionStore(s3JobLogStore, () -> {
            ConnectionProvider provider = connectionProviderProvider.getObject();
            SqlDialect dialect = sqlDialectProvider.getIfAvailable(() -> DialectDetector.detect(provider));
            return new JdbcRetentionStore(provider, dialect);
        });
    }

    @Bean(name = "atengJobS3ArchiveEventSink")
    @ConditionalOnBean(S3JobLogStore.class)
    @ConditionalOnMissingBean(name = "atengJobS3ArchiveEventSink")
    public ExecutionEventSink atengJobS3ArchiveEventSink(S3JobLogStore s3JobLogStore) {
        return s3JobLogStore.asTerminationEventSink();
    }
}
