package io.github.atengk.job.worker.spring.schema;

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
import io.github.atengk.job.core.spi.JobSchemaGenerator;
import io.github.atengk.job.worker.spring.json.WorkerJacksonJobJsonCodec;

import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 面向跨库零 DB Worker 的 {@code victools/jsonschema-generator} 4.x {@link JobSchemaGenerator} 实现。
 *
 * <p>输出标准 JSON Schema Draft 2020-12，自动整合 Jackson 注解并在类路径存在
 * {@code jakarta.validation.constraints.NotNull} 时自动启用 Jakarta Validation 约束模块，
 * 供启动期经 {@code HttpPullTransport} 上报至 {@code ateng-job-server} 按 DB-Wins 规则建档。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerVictoolsJobSchemaGenerator implements JobSchemaGenerator {

    private static final boolean JAKARTA_VALIDATION_PRESENT = isClassPresent(
            "jakarta.validation.constraints.NotNull", WorkerVictoolsJobSchemaGenerator.class.getClassLoader());

    private final SchemaGenerator generator;
    private final ConcurrentHashMap<Type, String> cache = new ConcurrentHashMap<>();

    public WorkerVictoolsJobSchemaGenerator() {
        this(null);
    }

    public WorkerVictoolsJobSchemaGenerator(ObjectMapper objectMapper) {
        ObjectMapper effectiveMapper = objectMapper != null
                ? objectMapper
                : WorkerJacksonJobJsonCodec.createCleanObjectMapper();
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
