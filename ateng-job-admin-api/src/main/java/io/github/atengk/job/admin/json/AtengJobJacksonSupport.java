package io.github.atengk.job.admin.json;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * {@code ateng-job} 内部协议、存储与控制面专用干净 Jackson {@link ObjectMapper} 构造工具（#165 / ADR-0002）。
 *
 * <p>显式对齐 Spring Boot 干净默认基线（自动注册 Java Time / ParameterNames / JDK8 模块，
 * 关闭时间戳日期序列化与未知字段失败），且彻底脱离宿主容器全局 {@link ObjectMapper} 的
 * {@code Long -> String}、{@code SNAKE_CASE} 或全局日期格式等定制污染。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class AtengJobJacksonSupport {

    private AtengJobJacksonSupport() {
    }

    /**
     * 构造一份不受宿主全局序列化定制影响的干净 {@link ObjectMapper} 实例。
     */
    public static ObjectMapper createCleanObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return mapper;
    }
}
