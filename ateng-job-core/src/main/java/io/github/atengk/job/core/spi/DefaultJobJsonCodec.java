package io.github.atengk.job.core.spi;

import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JDK 17 零第三方依赖的轻量 {@link JobJsonCodec} 默认实现。
 *
 * <p>支持 {@code null}、{@link Void}、基本类型及包装类、{@link String}、{@link BigDecimal}、
 * {@link List}、{@link Map} 与 Java 17 {@code record}（含嵌套 {@code record} 与泛型集合组件）。
 * Spring Boot 宿主环境中推荐由适配层注入复用宿主 Jackson 的实现。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class DefaultJobJsonCodec implements JobJsonCodec {

    // ===== 1. 序列化 =====

    @Override
    public String toJson(Object value) {
        StringBuilder sb = new StringBuilder(64);
        writeValue(value, sb);
        return sb.toString();
    }

    private void writeValue(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String str) {
            writeString(str, sb);
        } else if (value instanceof Boolean) {
            sb.append(value);
        } else if (value instanceof Double d) {
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("JSON 不支持非有限浮点数: " + d);
            }
            sb.append(d);
        } else if (value instanceof Float f) {
            if (!Float.isFinite(f)) {
                throw new IllegalArgumentException("JSON 不支持非有限浮点数: " + f);
            }
            sb.append(f);
        } else if (value instanceof Number) {
            sb.append(value);
        } else if (value instanceof Enum<?> e) {
            writeString(e.name(), sb);
        } else if (value instanceof Map<?, ?> map) {
            writeMap(map, sb);
        } else if (value instanceof Collection<?> collection) {
            writeCollection(collection, sb);
        } else if (value.getClass().isRecord()) {
            writeRecord(value, sb);
        } else {
            throw new IllegalArgumentException("DefaultJobJsonCodec 不支持的序列化类型: " + value.getClass().getName());
        }
    }

    private void writeRecord(Object record, StringBuilder sb) {
        RecordComponent[] components = record.getClass().getRecordComponents();
        sb.append('{');
        for (int i = 0; i < components.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            RecordComponent component = components[i];
            writeString(component.getName(), sb);
            sb.append(':');
            try {
                java.lang.reflect.Method accessor = component.getAccessor();
                accessor.setAccessible(true);
                Object fieldValue = accessor.invoke(record);
                writeValue(fieldValue, sb);
            } catch (ReflectiveOperationException e) {
                throw new IllegalArgumentException("读取 record 字段失败: " + component.getName(), e);
            }
        }
        sb.append('}');
    }

    private void writeMap(Map<?, ?> map, StringBuilder sb) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            writeString(String.valueOf(entry.getKey()), sb);
            sb.append(':');
            writeValue(entry.getValue(), sb);
        }
        sb.append('}');
    }

    private void writeCollection(Collection<?> collection, StringBuilder sb) {
        sb.append('[');
        boolean first = true;
        for (Object item : collection) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            writeValue(item, sb);
        }
        sb.append(']');
    }

    private void writeString(String value, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ===== 2. 反序列化与类型转换 =====

    @Override
    public <T> T fromJson(String json, Class<T> type) {
        if (type == Void.class || json == null || json.isBlank()) {
            return null;
        }
        Parser parser = new Parser(json);
        Object raw = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.isEnd()) {
            throw new IllegalArgumentException("JSON 末尾存在多余字符，位置: " + parser.pos);
        }
        @SuppressWarnings("unchecked")
        T converted = (T) convert(raw, type);
        return converted;
    }

    private Object convert(Object raw, Type targetType) {
        if (raw == null) {
            return null;
        }
        Class<?> rawClass = extractRawClass(targetType);
        if (rawClass == Object.class) {
            return raw;
        }
        if (rawClass == String.class) {
            return raw instanceof String s ? s : String.valueOf(raw);
        }
        if (rawClass == Boolean.class || rawClass == boolean.class) {
            if (raw instanceof Boolean b) {
                return b;
            }
            throw new IllegalArgumentException("无法将值转换为 boolean: " + raw);
        }
        if (rawClass == Integer.class || rawClass == int.class) {
            return Math.toIntExact(toExactLong(raw, "int"));
        }
        if (rawClass == Long.class || rawClass == long.class) {
            return toExactLong(raw, "long");
        }
        if (rawClass == Double.class || rawClass == double.class) {
            return toNumber(raw).doubleValue();
        }
        if (rawClass == BigDecimal.class) {
            return raw instanceof BigDecimal bd ? bd : new BigDecimal(String.valueOf(raw));
        }
        if (rawClass.isEnum()) {
            return convertEnum(raw, rawClass);
        }
        if (List.class.isAssignableFrom(rawClass)) {
            return convertList(raw, targetType);
        }
        if (Map.class.isAssignableFrom(rawClass)) {
            return convertMap(raw, targetType);
        }
        if (rawClass.isRecord()) {
            return convertRecord(raw, rawClass);
        }
        throw new IllegalArgumentException("DefaultJobJsonCodec 不支持的反序列化目标类型: " + rawClass.getName());
    }

    private Long toExactLong(Object raw, String targetName) {
        Number number = toNumber(raw);
        if (number instanceof Long l) {
            return l;
        }
        if (number instanceof Integer i) {
            return i.longValue();
        }
        try {
            return new BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("无法无损转换为 " + targetName + ": " + raw, e);
        }
    }

    private Number toNumber(Object raw) {
        if (raw instanceof Number n) {
            return n;
        }
        throw new IllegalArgumentException("无法将非数值转换为数字: " + raw);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object convertEnum(Object raw, Class<?> enumClass) {
        return Enum.valueOf((Class<? extends Enum>) enumClass, String.valueOf(raw));
    }

    private List<Object> convertList(Object raw, Type targetType) {
        if (!(raw instanceof List<?> source)) {
            throw new IllegalArgumentException("期望 JSON 数组，实际为: " + raw.getClass().getSimpleName());
        }
        Type elementType = Object.class;
        if (targetType instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1) {
            elementType = pt.getActualTypeArguments()[0];
        }
        List<Object> result = new ArrayList<>(source.size());
        for (Object item : source) {
            result.add(convert(item, elementType));
        }
        return result;
    }

    private Map<String, Object> convertMap(Object raw, Type targetType) {
        if (!(raw instanceof Map<?, ?> source)) {
            throw new IllegalArgumentException("期望 JSON 对象，实际为: " + raw.getClass().getSimpleName());
        }
        Type valueType = Object.class;
        if (targetType instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 2) {
            valueType = pt.getActualTypeArguments()[1];
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), convert(entry.getValue(), valueType));
        }
        return result;
    }

    private Object convertRecord(Object raw, Class<?> recordClass) {
        if (!(raw instanceof Map<?, ?> source)) {
            throw new IllegalArgumentException("期望 JSON 对象以构造 record " + recordClass.getName());
        }
        RecordComponent[] components = recordClass.getRecordComponents();
        Class<?>[] paramTypes = new Class<?>[components.length];
        Object[] args = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            paramTypes[i] = component.getType();
            Object rawValue = source.get(component.getName());
            args[i] = rawValue == null ? defaultPrimitiveValue(paramTypes[i]) : convert(rawValue, component.getGenericType());
        }
        try {
            Constructor<?> canonical = recordClass.getDeclaredConstructor(paramTypes);
            canonical.setAccessible(true);
            return canonical.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("构造 record 失败: " + recordClass.getName(), e);
        }
    }

    private static Class<?> extractRawClass(Type type) {
        if (type instanceof Class<?> cls) {
            return cls;
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> cls) {
            return cls;
        }
        return Object.class;
    }

    private static Object defaultPrimitiveValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0d;
        }
        throw new IllegalArgumentException("不支持的基本类型默认值: " + type.getName());
    }

    // ===== 3. 递归下降 JSON 解析器 =====

    private static final class Parser {
        private final String input;
        private int pos;

        Parser(String input) {
            this.input = input;
        }

        boolean isEnd() {
            return pos >= input.length();
        }

        void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                pos++;
            }
        }

        Object parseValue() {
            skipWhitespace();
            if (isEnd()) {
                throw new IllegalArgumentException("意外的 JSON 结尾");
            }
            char ch = input.charAt(pos);
            return switch (ch) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (ch == '-' || Character.isDigit(ch)) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException("非法 JSON 字符 '" + ch + "'，位置: " + pos);
                }
            };
        }

        private Map<String, Object> parseObject() {
            pos++; // 跳过 '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (!isEnd() && input.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (isEnd() || input.charAt(pos) != '"') {
                    throw new IllegalArgumentException("JSON 对象键必须为字符串，位置: " + pos);
                }
                String key = parseString();
                skipWhitespace();
                expect(':');
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (isEnd()) {
                    throw new IllegalArgumentException("JSON 对象未闭合");
                }
                char sep = input.charAt(pos++);
                if (sep == '}') {
                    return map;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("期望 ',' 或 '}'，位置: " + (pos - 1));
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // 跳过 '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (!isEnd() && input.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (isEnd()) {
                    throw new IllegalArgumentException("JSON 数组未闭合");
                }
                char sep = input.charAt(pos++);
                if (sep == ']') {
                    return list;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("期望 ',' 或 ']'，位置: " + (pos - 1));
                }
            }
        }

        private String parseString() {
            pos++; // 跳过开头 '"'
            StringBuilder sb = new StringBuilder();
            while (!isEnd()) {
                char ch = input.charAt(pos++);
                if (ch == '"') {
                    return sb.toString();
                }
                if (ch == '\\') {
                    if (isEnd()) {
                        throw new IllegalArgumentException("字符串转义未闭合");
                    }
                    char escaped = input.charAt(pos++);
                    switch (escaped) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > input.length()) {
                                throw new IllegalArgumentException("Unicode 转义长度不足，位置: " + pos);
                            }
                            String hex = input.substring(pos, pos + 4);
                            pos += 4;
                            sb.append((char) Integer.parseInt(hex, 16));
                        }
                        default -> throw new IllegalArgumentException("非法转义符: \\" + escaped);
                    }
                } else {
                    sb.append(ch);
                }
            }
            throw new IllegalArgumentException("JSON 字符串未闭合");
        }

        private Number parseNumber() {
            int start = pos;
            if (input.charAt(pos) == '-') {
                pos++;
            }
            while (!isEnd() && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            boolean isDecimal = false;
            if (!isEnd() && input.charAt(pos) == '.') {
                isDecimal = true;
                pos++;
                while (!isEnd() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
            }
            if (!isEnd() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                isDecimal = true;
                pos++;
                if (!isEnd() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) {
                    pos++;
                }
                while (!isEnd() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
            }
            String token = input.substring(start, pos);
            try {
                // 使用 if/else 而非三元表达式，避免 Double/Long 装箱提升把整数变为 12.0
                if (isDecimal) {
                    return Double.parseDouble(token);
                }
                return Long.parseLong(token);
            } catch (NumberFormatException e) {
                return new BigDecimal(token);
            }
        }

        private Object parseLiteral(String literal, Object value) {
            if (input.startsWith(literal, pos)) {
                pos += literal.length();
                return value;
            }
            throw new IllegalArgumentException("非法 JSON 字面量，位置: " + pos);
        }

        private void expect(char expected) {
            if (isEnd() || input.charAt(pos) != expected) {
                throw new IllegalArgumentException("期望字符 '" + expected + "'，位置: " + pos);
            }
            pos++;
        }
    }
}
