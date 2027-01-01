package io.github.atengk.job.worker.spring.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.lang.reflect.Type;
import java.util.Objects;

/**
 * 基于独立干净 Jackson 2 {@link ObjectMapper} 的远程 Worker {@link JobJsonCodec} 实现（#165 / ADR-0002），
 * 支持完整泛型 {@link Type} 反序列化且彻底免疫宿主全局序列化定制污染。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerJacksonJobJsonCodec implements JobJsonCodec {

    private final ObjectMapper objectMapper;

    public WorkerJacksonJobJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    /**
     * 构造对齐 Spring Boot 干净基线的独立 {@link ObjectMapper}，避免受宿主全局
     * {@code Long -> String} 或命名策略污染。
     */
    public static ObjectMapper createCleanObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return mapper;
    }

    @Override
    public String toJson(Object value) {
        if (value == null) {
            return "null";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("JSON 序列化失败: " + value.getClass().getName(), ex);
        }
    }

    @Override
    public <T> T fromJson(String json, Class<T> type) {
        if (type == null || type == Void.class || type == void.class || json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("JSON 反序列化失败: target=" + type.getName(), ex);
        }
    }

    @Override
    public Object fromJson(String json, Type type) {
        if (type == null || type == Void.class || type == void.class || json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, objectMapper.constructType(type));
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("JSON 泛型反序列化失败: target=" + type.getTypeName(), ex);
        }
    }
}
