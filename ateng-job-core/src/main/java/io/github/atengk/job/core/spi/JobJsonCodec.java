package io.github.atengk.job.core.spi;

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
}
