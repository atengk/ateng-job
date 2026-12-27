package io.github.atengk.job.core.spi;

import java.lang.reflect.Type;

/**
 * 任务入参 DTO 的 JSON Schema 推导 SPI，适配层可通过 {@code victools/jsonschema-generator} 提供实现。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface JobSchemaGenerator {

    /**
     * 根据入参类型生成标准 JSON Schema Draft 2020-12 文本。
     *
     * @param parameterType 任务入参类型
     * @return JSON Schema 字符串；无参类型（{@code null}/{@code Void}）返回 {@code null}
     */
    String generateSchema(Class<?> parameterType);

    /**
     * 根据保留完整泛型信息的 {@link Type} 生成标准 JSON Schema 文本。
     *
     * @param parameterType 任务入参泛型类型
     * @return JSON Schema 字符串；无参类型返回 {@code null}
     */
    default String generateSchema(Type parameterType) {
        if (parameterType == null || parameterType == Void.class || parameterType == void.class) {
            return null;
        }
        if (parameterType instanceof Class<?> cls) {
            return generateSchema(cls);
        }
        if (parameterType instanceof java.lang.reflect.ParameterizedType pt
                && pt.getRawType() instanceof Class<?> raw) {
            return generateSchema(raw);
        }
        return generateSchema(Object.class);
    }

    /**
     * 返回纯 JDK 17 零第三方依赖的反射兜底 Schema 生成器。
     *
     * @return JSON Schema Draft 2020-12 反射兜底生成器
     */
    static JobSchemaGenerator reflectionFallback() {
        return ReflectionJobSchemaGenerator.INSTANCE;
    }
}
