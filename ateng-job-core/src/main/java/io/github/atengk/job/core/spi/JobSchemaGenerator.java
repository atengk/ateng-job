package io.github.atengk.job.core.spi;

/**
 * 任务入参 DTO 的 JSON Schema 推导 SPI，适配层可通过 {@code victools/jsonschema-generator} 提供实现。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface JobSchemaGenerator {

    /**
     * 根据入参类型生成标准 JSON Schema 文本。
     *
     * @param parameterType 任务入参类型
     * @return JSON Schema 字符串
     */
    String generateSchema(Class<?> parameterType);
}
