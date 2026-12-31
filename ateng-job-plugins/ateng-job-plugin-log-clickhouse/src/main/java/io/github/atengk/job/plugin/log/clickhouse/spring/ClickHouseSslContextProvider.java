package io.github.atengk.job.plugin.log.clickhouse.spring;

import javax.net.ssl.SSLContext;

/**
 * 为 {@link AtengJobClickHouseLogAutoConfiguration} 提供自定义 TLS {@link SSLContext} 的专用 Spring Bean 契约。
 *
 * <p>采用专用函数式接口而非直接按 {@link SSLContext} 类型注入，避免误捕获业务宿主中其他
 * HTTP/MQ 客户端注册的通用 {@link SSLContext} Bean。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@FunctionalInterface
public interface ClickHouseSslContextProvider {

    /**
     * 返回供 ClickHouse 纯 JDK {@code HttpClient} 使用的自定义 {@link SSLContext}。
     */
    SSLContext getSslContext();
}
