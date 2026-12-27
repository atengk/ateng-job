package io.github.atengk.job.admin.dto;

/**
 * {@code JobDefinition} 参数 JSON Schema 响应（{@code GET /definitions/{key}/schema}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record DefinitionSchemaResponse(
        String definitionKey,
        String handlerName,
        String paramsSchema,
        String defaultParams
) {
}
