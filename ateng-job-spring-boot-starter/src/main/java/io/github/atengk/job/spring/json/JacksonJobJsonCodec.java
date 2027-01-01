package io.github.atengk.job.spring.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.lang.reflect.Type;
import java.util.Objects;

/**
 * 基于独立干净 Jackson 2 {@link ObjectMapper} 的 {@link JobJsonCodec} 实现（#165 / ADR-0002），
 * 支持完整泛型 {@link Type} 反序列化且免疫宿主全局序列化定制污染。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JacksonJobJsonCodec implements JobJsonCodec {

    private final ObjectMapper objectMapper;

    public JacksonJobJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Override
    public String toJson(Object value) {
        if (value == null) {
            return "null";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("JSON 序列化失败: " + value.getClass().getName(), e);
        }
    }

    @Override
    public <T> T fromJson(String json, Class<T> type) {
        if (type == null || type == Void.class || type == void.class || json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("JSON 反序列化失败: target=" + type.getName(), e);
        }
    }

    @Override
    public Object fromJson(String json, Type type) {
        if (type == null || type == Void.class || type == void.class || json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, objectMapper.constructType(type));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("JSON 泛型反序列化失败: target=" + type.getTypeName(), e);
        }
    }
}
