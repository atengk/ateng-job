package io.github.atengk.job.admin.schema;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.victools.jsonschema.generator.Option;
import com.github.victools.jsonschema.generator.OptionPreset;
import com.github.victools.jsonschema.generator.SchemaGenerator;
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder;
import com.github.victools.jsonschema.generator.SchemaVersion;
import com.github.victools.jsonschema.module.jackson.JacksonModule;
import com.github.victools.jsonschema.module.jackson.JacksonOption;
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationModule;
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationOption;
import io.github.atengk.job.admin.json.AtengJobJacksonSupport;
import io.github.atengk.job.core.spi.JobSchemaGenerator;

import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于 {@code victools/jsonschema-generator} 4.x 的 {@link JobSchemaGenerator} 适配层实现。
 *
 * <p>输出标准 JSON Schema Draft 2020-12，自动整合 Jackson 注解（字段名、顺序、必填、枚举与描述），
 * 并在类路径存在 {@code jakarta.validation.constraints.NotNull} 时自动启用 Jakarta Validation 约束模块；
 * 推导结果按 {@link Type} 缓存在 {@link ConcurrentHashMap} 中。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class VictoolsJobSchemaGenerator implements JobSchemaGenerator {

    private static final boolean JAKARTA_VALIDATION_PRESENT = isClassPresent(
            "jakarta.validation.constraints.NotNull", VictoolsJobSchemaGenerator.class.getClassLoader());

    private final SchemaGenerator generator;
    private final ConcurrentHashMap<Type, String> cache = new ConcurrentHashMap<>();

    public VictoolsJobSchemaGenerator() {
        this(null);
    }

    public VictoolsJobSchemaGenerator(ObjectMapper objectMapper) {
        ObjectMapper effectiveMapper = objectMapper != null
                ? objectMapper
                : AtengJobJacksonSupport.createCleanObjectMapper();
        SchemaGeneratorConfigBuilder configBuilder = new SchemaGeneratorConfigBuilder(
                effectiveMapper, SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON);
        configBuilder.with(Option.STANDARD_FORMATS);
        configBuilder.with(Option.MAP_VALUES_AS_ADDITIONAL_PROPERTIES);
        configBuilder.with(new JacksonModule(
                JacksonOption.RESPECT_JSONPROPERTY_ORDER,
                JacksonOption.RESPECT_JSONPROPERTY_REQUIRED,
                JacksonOption.FLATTENED_ENUMS_FROM_JSONVALUE
        ));
        if (JAKARTA_VALIDATION_PRESENT) {
            configBuilder.with(new JakartaValidationModule(
                    JakartaValidationOption.INCLUDE_PATTERN_EXPRESSIONS,
                    JakartaValidationOption.NOT_NULLABLE_FIELD_IS_REQUIRED
            ));
        }
        this.generator = new SchemaGenerator(configBuilder.build());
    }

    @Override
    public String generateSchema(Class<?> parameterType) {
        return generateSchema((Type) parameterType);
    }

    @Override
    public String generateSchema(Type parameterType) {
        if (parameterType == null || parameterType == Void.class || parameterType == void.class) {
            return null;
        }
        return cache.computeIfAbsent(parameterType, type -> generator.generateSchema(type).toString());
    }

    private static boolean isClassPresent(String className, ClassLoader classLoader) {
        try {
            Class.forName(className, false, classLoader);
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }
}
