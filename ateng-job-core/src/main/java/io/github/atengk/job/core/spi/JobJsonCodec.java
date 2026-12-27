package io.github.atengk.job.core.spi;

import java.lang.reflect.Type;

/**
 * JSON 编解码 SPI，隔离纯内核与 Jackson 2 / Jackson 3。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobJsonCodec {

    /**
     * 将对象序列化为 JSON 字符串。
     *
     * @param value 待序列化对象，允许为 {@code null}
     * @return JSON 文本
     */
    String toJson(Object value);

    /**
     * 将 JSON 字符串反序列化为目标类型。
     *
     * @param json JSON 文本，允许为 {@code null} 或空白
     * @param type 目标类型
     * @param <T>  返回值类型
     * @return 反序列化后的实例；输入为空或 {@code null} 字面量时返回 {@code null}
     */
    <T> T fromJson(String json, Class<T> type);

    /**
     * 将 JSON 字符串按完整泛型 {@link Type} 反序列化。
     *
     * <p>默认实现仅提取裸 {@link Class} 并委派给 {@link #fromJson(String, Class)}；
     * 宿主框架适配层（如 Jackson）可覆盖此方法以完整保留嵌套泛型信息。</p>
     *
     * @param json JSON 文本，允许为 {@code null} 或空白
     * @param type 目标泛型类型
     * @return 反序列化后的实例；输入为空、{@code Void} 或 {@code null} 字面量时返回 {@code null}
     */
    default Object fromJson(String json, Type type) {
        if (type instanceof Class<?> cls) {
            return fromJson(json, cls);
        }
        if (type instanceof java.lang.reflect.ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            return fromJson(json, raw);
        }
        return fromJson(json, Object.class);
    }
}
