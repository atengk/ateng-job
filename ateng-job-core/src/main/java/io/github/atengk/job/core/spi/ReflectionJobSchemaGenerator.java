package io.github.atengk.job.core.spi;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 纯 JDK 17 零第三方依赖的 {@link JobSchemaGenerator} 反射兜底实现。
 *
 * <p>在无 {@code victools} 的纯 Java 内核场景下为基本类型、{@link String}、枚举、日期时间/URI、
 * 集合/数组、{@link Map}、Java {@code record}、POJO 及嵌套泛型 {@link ParameterizedType}
 * 输出标准 JSON Schema Draft 2020-12，并通过最大深度（5）与访问集合防止循环引用栈溢出。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class ReflectionJobSchemaGenerator implements JobSchemaGenerator {

    static final ReflectionJobSchemaGenerator INSTANCE = new ReflectionJobSchemaGenerator();

    private static final String DRAFT_2020_12 = "https://json-schema.org/draft/2020-12/schema";
    private static final int MAX_DEPTH = 5;

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    private ReflectionJobSchemaGenerator() {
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
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", DRAFT_2020_12);
        Set<Type> visiting = new HashSet<>();
        root.putAll(buildNode(parameterType, Map.of(), visiting, 0));
        return jsonCodec.toJson(root);
    }

    private Map<String, Object> buildNode(Type type,
                                          Map<TypeVariable<?>, Type> typeBindings,
                                          Set<Type> visiting,
                                          int depth) {
        if (depth > MAX_DEPTH || type == null || type == Object.class) {
            return mapOf("type", "object");
        }
        Type resolved = resolveTypeVariable(type, typeBindings);
        if (resolved instanceof ParameterizedType pt) {
            return buildParameterized(pt, typeBindings, visiting, depth);
        }
        if (!(resolved instanceof Class<?> cls)) {
            return mapOf("type", "object");
        }
        if (cls == Void.class || cls == void.class) {
            return mapOf("type", "null");
        }
        if (cls == String.class || cls == CharSequence.class || cls == char.class || cls == Character.class) {
            return mapOf("type", "string");
        }
        if (cls == boolean.class || cls == Boolean.class) {
            return mapOf("type", "boolean");
        }
        if (cls == byte.class || cls == Byte.class
                || cls == short.class || cls == Short.class
                || cls == int.class || cls == Integer.class
                || cls == long.class || cls == Long.class
                || cls == BigInteger.class) {
            return mapOf("type", "integer");
        }
        if (cls == float.class || cls == Float.class
                || cls == double.class || cls == Double.class
                || cls == BigDecimal.class) {
            return mapOf("type", "number");
        }
        if (cls == LocalDate.class) {
            return mapOf("type", "string", "format", "date");
        }
        if (cls == Instant.class || cls == OffsetDateTime.class
                || cls == ZonedDateTime.class || cls == LocalDateTime.class) {
            return mapOf("type", "string", "format", "date-time");
        }
        if (cls == UUID.class) {
            return mapOf("type", "string", "format", "uuid");
        }
        if (cls == URI.class || cls == URL.class) {
            return mapOf("type", "string", "format", "uri");
        }
        if (cls.isEnum()) {
            Object[] constants = cls.getEnumConstants();
            List<String> names = java.util.Arrays.stream(constants)
                    .map(item -> ((Enum<?>) item).name())
                    .toList();
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "string");
            node.put("enum", names);
            return node;
        }
        if (cls.isArray()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "array");
            node.put("items", buildNode(cls.getComponentType(), typeBindings, visiting, depth + 1));
            return node;
        }
        if (Collection.class.isAssignableFrom(cls)) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "array");
            node.put("items", mapOf("type", "object"));
            return node;
        }
        if (Map.class.isAssignableFrom(cls)) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "object");
            node.put("additionalProperties", true);
            return node;
        }
        return buildObjectNode(cls, cls, typeBindings, visiting, depth);
    }

    private Map<String, Object> buildParameterized(ParameterizedType pt,
                                                   Map<TypeVariable<?>, Type> parentBindings,
                                                   Set<Type> visiting,
                                                   int depth) {
        if (!(pt.getRawType() instanceof Class<?> raw)) {
            return mapOf("type", "object");
        }
        Type[] args = pt.getActualTypeArguments();
        if (Collection.class.isAssignableFrom(raw)) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "array");
            Type itemType = args.length == 1 ? resolveTypeVariable(args[0], parentBindings) : Object.class;
            node.put("items", buildNode(itemType, parentBindings, visiting, depth + 1));
            return node;
        }
        if (Map.class.isAssignableFrom(raw)) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "object");
            if (args.length == 2) {
                Type valueType = resolveTypeVariable(args[1], parentBindings);
                node.put("additionalProperties", buildNode(valueType, parentBindings, visiting, depth + 1));
            } else {
                node.put("additionalProperties", true);
            }
            return node;
        }
        Map<TypeVariable<?>, Type> merged = new LinkedHashMap<>(parentBindings);
        TypeVariable<?>[] vars = raw.getTypeParameters();
        for (int i = 0; i < vars.length && i < args.length; i++) {
            merged.put(vars[i], resolveTypeVariable(args[i], parentBindings));
        }
        return buildObjectNode(raw, pt, merged, visiting, depth);
    }

    private Map<String, Object> buildObjectNode(Class<?> cls,
                                                Type visitKey,
                                                Map<TypeVariable<?>, Type> typeBindings,
                                                Set<Type> visiting,
                                                int depth) {
        // 使用规范化 Type（含泛型实参）判重，既拦截自引用循环又避免误截断 Wrapper<Wrapper<String>> 等非循环嵌套泛型
        if (!visiting.add(visitKey)) {
            return mapOf("type", "object");
        }
        try {
            Map<String, Object> properties = new LinkedHashMap<>();
            if (cls.isRecord()) {
                for (RecordComponent rc : cls.getRecordComponents()) {
                    properties.put(rc.getName(), buildNode(rc.getGenericType(), typeBindings, visiting, depth + 1));
                }
            } else {
                Class<?> current = cls;
                while (current != null && current != Object.class) {
                    for (Field field : current.getDeclaredFields()) {
                        int mod = field.getModifiers();
                        if (Modifier.isStatic(mod) || Modifier.isTransient(mod) || field.isSynthetic()) {
                            continue;
                        }
                        properties.putIfAbsent(field.getName(),
                                buildNode(field.getGenericType(), typeBindings, visiting, depth + 1));
                    }
                    current = current.getSuperclass();
                }
            }
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "object");
            node.put("properties", properties);
            return node;
        } finally {
            visiting.remove(visitKey);
        }
    }

    private static Type resolveTypeVariable(Type type, Map<TypeVariable<?>, Type> bindings) {
        Type current = type;
        int guard = 0;
        while (current instanceof TypeVariable<?> tv && bindings.containsKey(tv) && guard < 8) {
            current = bindings.get(tv);
            guard++;
        }
        return current;
    }

    private static Map<String, Object> mapOf(String k, Object v) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(k, v);
        return map;
    }

    private static Map<String, Object> mapOf(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(k1, v1);
        map.put(k2, v2);
        return map;
    }
}
