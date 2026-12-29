package io.github.atengk.job.transport.http.protocol.client;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.JobDefinition;

import java.util.List;

/**
 * {@code /internal/worker/client/*} 定义动态管控、审计回滚与 Cron 预演 Wire DTO 协议集合。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class ClientDefinitionProtocol {

    private ClientDefinitionProtocol() {
    }

    /**
     * 按租户域与定义键定位受管定义的请求（用于查询、删除与全量修订列举）。
     */
    public record DefinitionKeyPayload(String tenantId, String definitionKey) {
    }

    /**
     * 单个受管定义查询响应。
     */
    public record DefinitionLookupResponse(boolean found, JobDefinition definition) {
    }

    /**
     * 列出受管定义请求（{@code allTenants=true} 时列出当前机器凭证授权范围内的全部租户定义）。
     */
    public record ListDefinitionsPayload(String tenantId, boolean allTenants) {
    }

    /**
     * 受管定义列表响应。
     */
    public record DefinitionListResponse(List<JobDefinition> definitions) {
        public DefinitionListResponse {
            definitions = definitions == null ? List.of() : List.copyOf(definitions);
        }
    }

    /**
     * 启停受管定义请求（同步重算或清空 {@code next_fire_at} 并记录变更审计）。
     */
    public record SetDefinitionEnabledPayload(
            String tenantId,
            String definitionKey,
            boolean enabled,
            String updatedBy,
            String reason
    ) {
    }

    /**
     * 手动触发受管定义请求（{@code paramsSpecified=true} 且 {@code paramsJson=null} 表示显式清空入参）。
     */
    public record TriggerDefinitionPayload(
            String tenantId,
            String definitionKey,
            String paramsJson,
            boolean paramsSpecified,
            Long scheduledAt,
            Long delayMs,
            String bizKey,
            String triggeredBy,
            BizKeyConflictPolicy conflictPolicy,
            String traceParent
    ) {
        public TriggerDefinitionPayload(String tenantId,
                                        String definitionKey,
                                        String paramsJson,
                                        Long scheduledAt,
                                        Long delayMs,
                                        String bizKey,
                                        String triggeredBy,
                                        BizKeyConflictPolicy conflictPolicy,
                                        String traceParent) {
            this(tenantId, definitionKey, paramsJson, paramsJson != null, scheduledAt, delayMs,
                    bizKey, triggeredBy, conflictPolicy, traceParent);
        }
    }

    /**
     * 分页查询 {@code DefinitionRevision} 变更历史请求。
     */
    public record QueryRevisionsPayload(
            String tenantId,
            String definitionKey,
            DefinitionRevisionAction action,
            int page,
            int size
    ) {
    }

    /**
     * 分页查询 {@code DefinitionRevision} 响应（非泛型具体类型，保障纯 JDK 编解码无损）。
     */
    public record QueryRevisionsResponse(
            List<DefinitionRevision> items,
            long total,
            int page,
            int size
    ) {
        public QueryRevisionsResponse {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * 按修订版本号查询单条 {@code DefinitionRevision} 请求。
     */
    public record GetRevisionPayload(String tenantId, String definitionKey, long revisionNo) {
    }

    /**
     * 单条修订记录查询响应。
     */
    public record RevisionLookupResponse(boolean found, DefinitionRevision revision) {
    }

    /**
     * 全量修订记录列表响应。
     */
    public record RevisionListResponse(List<DefinitionRevision> revisions) {
        public RevisionListResponse {
            revisions = revisions == null ? List.of() : List.copyOf(revisions);
        }
    }

    /**
     * 6 位 Cron 表达式未来触发时刻预演请求（支持显式 IANA 时区与可选排除日历）。
     */
    public record PreviewCronPayload(
            String tenantId,
            String expression,
            String zoneId,
            int count,
            Long fromMs,
            String calendarKey
    ) {
    }
}
