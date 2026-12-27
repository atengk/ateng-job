package io.github.atengk.job.core.model;

/**
 * 标记已完成 JSON 序列化的原始参数载荷，用于透传参数快照并避免 {@code JobJsonCodec} 二次转义。
 *
 * @param json 合法的 JSON 文本
 * @author Ateng
 * @since 2026-12-27
 */
public record RawJson(String json) {
}
