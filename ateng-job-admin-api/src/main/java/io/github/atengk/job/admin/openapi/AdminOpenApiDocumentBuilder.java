package io.github.atengk.job.admin.openapi;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.atengk.job.admin.dto.BatchToggleDefinitionsRequest;
import io.github.atengk.job.admin.dto.BatchToggleDefinitionsResponse;
import io.github.atengk.job.admin.dto.BootstrapResponse;
import io.github.atengk.job.admin.dto.CalendarExportResponse;
import io.github.atengk.job.admin.dto.CancelByBizKeyRequest;
import io.github.atengk.job.admin.dto.CancelByBizKeyResponse;
import io.github.atengk.job.admin.dto.CancelExecutionResponse;
import io.github.atengk.job.admin.dto.CleanupOfflineNodesResponse;
import io.github.atengk.job.admin.dto.CancelWorkflowRunByBizKeyRequest;
import io.github.atengk.job.admin.dto.CancelWorkflowRunByBizKeyResponse;
import io.github.atengk.job.admin.dto.CancelWorkflowRunResponse;
import io.github.atengk.job.admin.dto.CreateCalendarRequest;
import io.github.atengk.job.admin.dto.CreateDefinitionRequest;
import io.github.atengk.job.admin.dto.CreateWorkflowRequest;
import io.github.atengk.job.admin.dto.CronPreviewRequest;
import io.github.atengk.job.admin.dto.CronPreviewResponse;
import io.github.atengk.job.admin.dto.DefinitionRevisionDetailResponse;
import io.github.atengk.job.admin.dto.DefinitionRevisionSummaryResponse;
import io.github.atengk.job.admin.dto.DefinitionSchemaResponse;
import io.github.atengk.job.admin.dto.ExclusionCalendarResponse;
import io.github.atengk.job.admin.dto.ExecutionChildrenResponse;
import io.github.atengk.job.admin.dto.ExecutionLogEndEvent;
import io.github.atengk.job.admin.dto.ExecutionLogHeartbeatEvent;
import io.github.atengk.job.admin.dto.ExecutionLogItemResponse;
import io.github.atengk.job.admin.dto.ExecutionLogPageResponse;
import io.github.atengk.job.admin.dto.ExecutionShardsResponse;
import io.github.atengk.job.admin.dto.HandlerSummaryResponse;
import io.github.atengk.job.admin.dto.ImportCalendarsRequest;
import io.github.atengk.job.admin.dto.ImportCalendarsResponse;
import io.github.atengk.job.admin.dto.JobDefinitionResponse;
import io.github.atengk.job.admin.dto.JobExecutionResponse;
import io.github.atengk.job.admin.dto.LogSearchHitResponse;
import io.github.atengk.job.admin.dto.OverviewMetricsResponse;
import io.github.atengk.job.admin.dto.RerunExecutionRequest;
import io.github.atengk.job.admin.dto.RerunExecutionResponse;
import io.github.atengk.job.admin.dto.ResumeShardingExecutionRequest;
import io.github.atengk.job.admin.dto.ResumeShardingExecutionResponse;
import io.github.atengk.job.admin.dto.ResumeWorkflowRunRequest;
import io.github.atengk.job.admin.dto.ResumeWorkflowRunResponse;
import io.github.atengk.job.admin.dto.RollbackDefinitionRequest;
import io.github.atengk.job.admin.dto.RollbackDefinitionResponse;
import io.github.atengk.job.admin.dto.RollbackWorkflowRequest;
import io.github.atengk.job.admin.dto.RollbackWorkflowResponse;
import io.github.atengk.job.admin.dto.ToggleWorkflowRequest;
import io.github.atengk.job.admin.dto.TriggerDefinitionRequest;
import io.github.atengk.job.admin.dto.TriggerWorkflowApiRequest;
import io.github.atengk.job.admin.dto.UpdateCalendarRequest;
import io.github.atengk.job.admin.dto.UpdateDefinitionRequest;
import io.github.atengk.job.admin.dto.UpdateWorkflowRequest;
import io.github.atengk.job.admin.dto.ValidateWorkflowDagRequest;
import io.github.atengk.job.admin.dto.ValidateWorkflowDagResponse;
import io.github.atengk.job.admin.dto.WorkerNodeDetailResponse;
import io.github.atengk.job.admin.dto.WorkerNodeResponse;
import io.github.atengk.job.admin.dto.WorkflowDefinitionResponse;
import io.github.atengk.job.admin.dto.WorkflowNodeRunResponse;
import io.github.atengk.job.admin.dto.WorkflowRevisionDetailResponse;
import io.github.atengk.job.admin.dto.WorkflowRevisionSummaryResponse;
import io.github.atengk.job.admin.dto.WorkflowRunDetailResponse;
import io.github.atengk.job.admin.dto.WorkflowRunResponse;
import io.github.atengk.job.admin.json.AtengJobJacksonSupport;
import io.github.atengk.job.admin.schema.VictoolsJobSchemaGenerator;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.LogLevel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 零 {@code springdoc} 依赖的 OpenAPI 3.1.0 文档构建器。
 *
 * <p>复用 {@link VictoolsJobSchemaGenerator} 为全部控制面 DTO 生成 JSON Schema Draft 2020-12，
 * 避免引入重型第三方 Swagger/OpenAPI 传递依赖树。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminOpenApiDocumentBuilder {

    private final ObjectMapper objectMapper;
    private final DefaultPrettyPrinter prettyPrinter;
    private final VictoolsJobSchemaGenerator schemaGenerator;
    private final String version;
    private final String tenantHeader;

    public AdminOpenApiDocumentBuilder(ObjectMapper objectMapper, String version) {
        this(objectMapper, version, AdminContextResolver.TENANT_HEADER);
    }

    public AdminOpenApiDocumentBuilder(ObjectMapper objectMapper, String version, String tenantHeader) {
        this.objectMapper = (objectMapper == null
                ? AtengJobJacksonSupport.createCleanObjectMapper()
                : objectMapper.copy())
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY);
        // 显式固定 LF 换行缩进，确保 Windows 与 Linux 导出及契约对拍逐字节一致
        DefaultIndenter lfIndenter = new DefaultIndenter("  ", "\n");
        this.prettyPrinter = new DefaultPrettyPrinter()
                .withObjectIndenter(lfIndenter)
                .withArrayIndenter(lfIndenter);
        this.schemaGenerator = new VictoolsJobSchemaGenerator(this.objectMapper);
        this.version = (version == null || version.isBlank()) ? "1.0.0" : version;
        this.tenantHeader = AdminContextResolver.validateTenantHeaderName(tenantHeader);
    }

    /**
     * 构建确定性排序、无时间戳抖动的 OpenAPI 3.1.0 JSON 文本（供运行时端点与静态契约校验共用）。
     */
    public String buildJson() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("openapi", "3.1.0");
        doc.put("jsonSchemaDialect", "https://json-schema.org/draft/2020-12/schema");
        doc.put("info", Map.of(
                "title", "ateng-job Admin Control Plane API",
                "version", version,
                "description", "零表权限委派、TenantScope 数据域隔离与控制面 REST API 契约",
                "license", Map.of("name", "Apache-2.0", "url", "https://www.apache.org/licenses/LICENSE-2.0")
        ));
        doc.put("servers", List.of(Map.of("url", "/ateng-job/api/v1", "description", "默认控制面 API 前缀")));
        doc.put("x-permissions", buildPermissionDictionary());
        doc.put("paths", buildPaths());
        doc.put("components", buildComponents());
        doc.put("security", List.of(Map.of("bearerAuth", List.of())));
        try {
            return objectMapper.writer(prettyPrinter).writeValueAsString(doc) + "\n";
        } catch (Exception ex) {
            throw new IllegalStateException("序列化 OpenAPI 3.1 文档失败", ex);
        }
    }

    private static Map<String, String> buildPermissionDictionary() {
        Map<String, String> perms = new LinkedHashMap<>();
        perms.put(JobPermission.READ.code(), "只读查看任务与工作流定义、执行/运行历史、修订审计、处理器、节点与大盘指标");
        perms.put(JobPermission.LOG_READ.code(), "读取任务执行结构化日志与实时 SSE 日志流");
        perms.put(JobPermission.DEFINITION_WRITE.code(), "创建、修改、启停、删除与回滚 JobDefinition / WorkflowDefinition / ExclusionCalendar");
        perms.put(JobPermission.EXECUTION_TRIGGER.code(), "手动触发任务或工作流、人工重跑、分片续跑或工作流断点续跑");
        perms.put(JobPermission.EXECUTION_CANCEL.code(), "取消活跃 PENDING/RUNNING 状态的任务执行或工作流运行实例");
        perms.put(JobPermission.TENANT_ADMIN.code(), "跨租户切换与管理平台级 global 定义域");
        return perms;
    }

    private Map<String, Object> buildPaths() {
        Map<String, Object> paths = new LinkedHashMap<>();

        paths.put("/bootstrap", Map.of(
                "get", op("bootstrap", "获取运行时引导配置、主体权限与租户域", "authenticated", null, false,
                        ref("BootstrapResponse"), "200",
                        withTenantHeader(List.of(queryParam("embed", "boolean", false))),
                        List.of("401", "403"))
        ));
        paths.put("/overview/metrics", Map.of(
                "get", op("overviewMetrics", "查询大盘聚合 KPI 与时序桶趋势", JobPermission.READ.code(), null, false,
                        ref("OverviewMetricsResponse"), "200",
                        withTenantHeader(List.of(queryParam("from", "string", false),
                                queryParam("to", "string", false),
                                queryParam("buckets", "integer", false),
                                queryParam("workerGroup", "string", false))),
                        List.of("400", "401", "403"))
        ));
        paths.put("/handlers", Map.of(
                "get", op("listHandlers", "列出本地与在线节点注册的 JobHandler", JobPermission.READ.code(), null, false,
                        arrayOf(ref("HandlerSummaryResponse")), "200",
                        withTenantHeader(List.of()),
                        List.of("401", "403"))
        ));
        paths.put("/nodes", Map.of(
                "get", op("listNodes", "分页查询集群 WorkerNode 存活、环境元数据与容量（ONLINE 置顶）", JobPermission.READ.code(), null, false,
                        pageOf("WorkerNodeResponse"), "200",
                        withTenantHeader(List.of(queryParam("workerGroup", "string", false),
                                queryParam("status", "string", false),
                                queryParam("page", "integer", false),
                                queryParam("size", "integer", false))),
                        List.of("400", "401", "403"))
        ));
        paths.put("/nodes/offline", Map.of(
                "delete", op("cleanupOfflineNodes", "批量清理主体数据域内处于 OFFLINE 状态的历史 WorkerNode",
                        JobPermission.DEFINITION_WRITE.code(), null, false,
                        ref("CleanupOfflineNodesResponse"), "200",
                        withTenantHeader(List.of(queryParam("workerGroup", "string", false))),
                        List.of("400", "401", "403"))
        ));
        Map<String, Object> nodeItemOps = new LinkedHashMap<>();
        nodeItemOps.put("get", op("nodeDetail", "查询单个 WorkerNode 详情、在途执行与近期执行历史", JobPermission.READ.code(), null, false,
                ref("WorkerNodeDetailResponse"), "200",
                withTenantHeader(List.of(pathParam("nodeId"))),
                List.of("400", "401", "403", "404")));
        nodeItemOps.put("delete", op("deleteOfflineNode", "手动删除单个处于 OFFLINE 状态的 WorkerNode（禁止删除 ONLINE 节点）",
                JobPermission.DEFINITION_WRITE.code(), null, false, null, "204",
                withTenantHeader(List.of(pathParam("nodeId"))),
                List.of("400", "401", "403", "404", "409")));
        paths.put("/nodes/{nodeId}", nodeItemOps);
        paths.put("/openapi.json", Map.of(
                "get", op("openApi", "导出 OpenAPI 3.1.0 文档", JobPermission.READ.code(), null, false,
                        Map.of("type", "object"), "200", List.of(),
                        List.of("401", "403", "404"))
        ));

        Map<String, Object> definitionsOps = new LinkedHashMap<>();
        definitionsOps.put("get", op("listDefinitions", "分页查询 JobDefinition", JobPermission.READ.code(), null, false,
                pageOf("JobDefinitionResponse"), "200",
                withTenantHeader(List.of(queryParam("workerGroup", "string", false),
                        queryParam("keyword", "string", false),
                        queryParam("triggerType", "string", false),
                        queryParam("enabled", "boolean", false),
                        queryParam("page", "integer", false),
                        queryParam("size", "integer", false))),
                List.of("400", "401", "403")));
        definitionsOps.put("post", op("createDefinition", "新建 JobDefinition", JobPermission.DEFINITION_WRITE.code(),
                ref("CreateDefinitionRequest"), true, ref("JobDefinitionResponse"), "201",
                withTenantHeader(List.of()),
                List.of("400", "401", "403", "409")));
        paths.put("/definitions", definitionsOps);

        Map<String, Object> defItemOps = new LinkedHashMap<>();
        defItemOps.put("get", op("getDefinition", "查询单个 JobDefinition", JobPermission.READ.code(), null, false,
                ref("JobDefinitionResponse"), "200",
                withTenantHeader(List.of(pathParam("key"))),
                List.of("401", "403", "404")));
        defItemOps.put("put", op("updateDefinition", "乐观锁更新 JobDefinition", JobPermission.DEFINITION_WRITE.code(),
                ref("UpdateDefinitionRequest"), true, ref("JobDefinitionResponse"), "200",
                withTenantHeader(List.of(pathParam("key"))),
                List.of("400", "401", "403", "404", "409")));
        defItemOps.put("delete", op("deleteDefinition", "删除无活跃执行且未被工作流引用的 JobDefinition", JobPermission.DEFINITION_WRITE.code(),
                null, false, null, "204",
                withTenantHeader(List.of(pathParam("key"))),
                List.of("401", "403", "404", "409")));
        paths.put("/definitions/{key}", defItemOps);

        paths.put("/definitions/batch-enable", Map.of(
                "post", op("batchEnableDefinitions", "批量启用 JobDefinition（返回逐项成功与失败明细）",
                        JobPermission.DEFINITION_WRITE.code(),
                        ref("BatchToggleDefinitionsRequest"), true, ref("BatchToggleDefinitionsResponse"), "200",
                        withTenantHeader(List.of()),
                        List.of("400", "401", "403"))
        ));
        paths.put("/definitions/batch-disable", Map.of(
                "post", op("batchDisableDefinitions", "批量停用 JobDefinition（返回逐项成功与失败明细）",
                        JobPermission.DEFINITION_WRITE.code(),
                        ref("BatchToggleDefinitionsRequest"), true, ref("BatchToggleDefinitionsResponse"), "200",
                        withTenantHeader(List.of()),
                        List.of("400", "401", "403"))
        ));
        paths.put("/definitions/{key}/enable", Map.of(
                "post", op("enableDefinition", "启用 JobDefinition 并重算下次触发时刻", JobPermission.DEFINITION_WRITE.code(),
                        null, false, ref("JobDefinitionResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"))),
                        List.of("401", "403", "404"))
        ));
        paths.put("/definitions/{key}/disable", Map.of(
                "post", op("disableDefinition", "停用 JobDefinition", JobPermission.DEFINITION_WRITE.code(),
                        null, false, ref("JobDefinitionResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"))),
                        List.of("401", "403", "404"))
        ));
        paths.put("/definitions/{key}/trigger", Map.of(
                "post", op("triggerDefinition", "手动触发一次 JobExecution", JobPermission.EXECUTION_TRIGGER.code(),
                        ref("TriggerDefinitionRequest"), false, ref("JobExecutionResponse"), "201",
                        withTenantHeader(List.of(pathParam("key"))),
                        List.of("400", "401", "403", "404", "409"))
        ));
        paths.put("/definitions/{key}/schema", Map.of(
                "get", op("getDefinitionSchema", "获取定义入参 JSON Schema", JobPermission.READ.code(),
                        null, false, ref("DefinitionSchemaResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"))),
                        List.of("401", "403", "404"))
        ));
        paths.put("/definitions/{key}/revisions", Map.of(
                "get", op("listDefinitionRevisions", "分页查询 JobDefinition 变更修订历史与字段级 Diff", JobPermission.READ.code(),
                        null, false, pageOf("DefinitionRevisionSummaryResponse"), "200",
                        withTenantHeader(List.of(
                                pathParam("key"),
                                queryEnumParam("action", false, List.of("CREATE", "UPDATE", "ENABLE", "DISABLE", "ROLLBACK")),
                                queryParam("page", "integer", false),
                                queryParam("size", "integer", false))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/definitions/{key}/revisions/{revisionNo}", Map.of(
                "get", op("getDefinitionRevision", "查询单条 DefinitionRevision 完整配置快照与字段 Diff", JobPermission.READ.code(),
                        null, false, ref("DefinitionRevisionDetailResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"), pathParam("revisionNo", "integer"))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/definitions/{key}/revisions/{revisionNo}/rollback", Map.of(
                "post", op("rollbackDefinition", "基于乐观锁一键追加式回滚 JobDefinition 至历史版本",
                        JobPermission.DEFINITION_WRITE.code(),
                        ref("RollbackDefinitionRequest"), false, ref("RollbackDefinitionResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"), pathParam("revisionNo", "integer"))),
                        List.of("400", "401", "403", "404", "409"))
        ));
        paths.put("/cron/preview", Map.of(
                "post", op("previewCron", "按指定时区与可选排除日历预演 6 位 Cron 未来 N 次触发时刻", JobPermission.READ.code(),
                        ref("CronPreviewRequest"), true, ref("CronPreviewResponse"), "200",
                        withTenantHeader(List.of()),
                        List.of("400", "401", "403", "404"))
        ));

        Map<String, Object> calendarsOps = new LinkedHashMap<>();
        calendarsOps.put("get", op("listCalendars", "分页查询当前租户及可选平台公共 ExclusionCalendar", JobPermission.READ.code(),
                null, false, pageOf("ExclusionCalendarResponse"), "200",
                withTenantHeader(List.of(
                        queryParam("includeGlobal", "boolean", false),
                        queryParam("keyword", "string", false),
                        queryParam("page", "integer", false),
                        queryParam("size", "integer", false))),
                List.of("400", "401", "403")));
        calendarsOps.put("post", op("createCalendar", "新建 ExclusionCalendar（写 global 域须 TENANT_ADMIN）",
                JobPermission.DEFINITION_WRITE.code(),
                ref("CreateCalendarRequest"), true, ref("ExclusionCalendarResponse"), "201",
                withTenantHeader(List.of()),
                List.of("400", "401", "403", "409")));
        paths.put("/calendars", calendarsOps);

        paths.put("/calendars/export", Map.of(
                "get", op("exportCalendars", "导出 ExclusionCalendar 年度节假日批量 JSON", JobPermission.READ.code(),
                        null, false, ref("CalendarExportResponse"), "200",
                        withTenantHeader(List.of(
                                queryParam("includeGlobal", "boolean", false),
                                queryParam("keys", "string", false))),
                        List.of("401", "403"))
        ));
        paths.put("/calendars/import", Map.of(
                "post", op("importCalendars", "批量导入 ExclusionCalendar JSON（写 global 域须 TENANT_ADMIN）",
                        JobPermission.DEFINITION_WRITE.code(),
                        ref("ImportCalendarsRequest"), true, ref("ImportCalendarsResponse"), "200",
                        withTenantHeader(List.of()),
                        List.of("400", "401", "403", "409"))
        ));

        Map<String, Object> calItemOps = new LinkedHashMap<>();
        calItemOps.put("get", op("getCalendar", "查询单个 ExclusionCalendar（默认租户优先回落 global）",
                JobPermission.READ.code(), null, false, ref("ExclusionCalendarResponse"), "200",
                withTenantHeader(List.of(
                        pathParam("key"),
                        queryEnumParam("scope", false, List.of("resolved", "tenant", "global")))),
                List.of("400", "401", "403", "404")));
        calItemOps.put("put", op("updateCalendar", "乐观锁更新 ExclusionCalendar 并联动重算受影响启用定义",
                JobPermission.DEFINITION_WRITE.code(),
                ref("UpdateCalendarRequest"), true, ref("ExclusionCalendarResponse"), "200",
                withTenantHeader(List.of(pathParam("key"))),
                List.of("400", "401", "403", "404", "409")));
        calItemOps.put("delete", op("deleteCalendar", "删除未被任意 JobDefinition 或 WorkflowDefinition 引用的 ExclusionCalendar",
                JobPermission.DEFINITION_WRITE.code(), null, false, null, "204",
                withTenantHeader(List.of(
                        pathParam("key"),
                        queryEnumParam("scope", false, List.of("tenant", "global")))),
                List.of("400", "401", "403", "404", "409")));
        paths.put("/calendars/{key}", calItemOps);

        paths.put("/executions", Map.of(
                "get", op("listExecutions", "按多维条件与精确到秒时间窗分页查询执行历史", JobPermission.READ.code(), null, false,
                        pageOf("JobExecutionResponse"), "200",
                        withTenantHeader(List.of(queryParam("definitionKey", "string", false),
                                queryParam("workerGroup", "string", false),
                                queryParam("status", "string", false),
                                queryParam("triggerSource", "string", false),
                                queryParam("bizKey", "string", false),
                                queryParam("traceParent", "string", false),
                                queryParam("from", "string", false),
                                queryParam("to", "string", false),
                                queryEnumParam("executionKind", false,
                                        Arrays.stream(ExecutionKind.values()).map(Enum::name).toList()),
                                queryParam("topLevelOnly", "boolean", false),
                                queryParam("leaseOwner", "string", false),
                                queryParam("page", "integer", false),
                                queryParam("size", "integer", false))),
                        List.of("400", "401", "403"))
        ));
        paths.put("/executions/{id}", Map.of(
                "get", op("getExecution", "查询单个 JobExecution 详情", JobPermission.READ.code(), null, false,
                        ref("JobExecutionResponse"), "200",
                        withTenantHeader(List.of(pathParam("id"))),
                        List.of("401", "403", "404"))
        ));
        paths.put("/executions/{id}/children", Map.of(
                "get", op("listExecutionChildren", "查询广播父执行实例下的子执行明细与聚合进度统计", JobPermission.READ.code(),
                        null, false, ref("ExecutionChildrenResponse"), "200",
                        withTenantHeader(List.of(pathParam("id"))),
                        List.of("401", "403", "404"))
        ));
        paths.put("/executions/{id}/shards", Map.of(
                "get", op("listExecutionShards", "分页筛选查询动态切片父执行实例的实时进度、聚合统计与子分片明细",
                        JobPermission.READ.code(),
                        null, false, ref("ExecutionShardsResponse"), "200",
                        withTenantHeader(List.of(
                                pathParam("id"),
                                queryEnumParam("status", false, List.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "CANCELLED", "DISCARDED")),
                                queryParam("page", "integer", false),
                                queryParam("size", "integer", false))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/executions/{id}/resume-failed-shards", Map.of(
                "post", op("resumeFailedShards", "面向终态动态切片父实例派生全新不可变实例续跑失败/取消分片",
                        JobPermission.EXECUTION_TRIGGER.code(),
                        ref("ResumeShardingExecutionRequest"), false, ref("ResumeShardingExecutionResponse"), "201",
                        withTenantHeader(List.of(pathParam("id"))),
                        List.of("400", "401", "403", "404", "409"))
        ));
        paths.put("/executions/cancel-by-biz-key", Map.of(
                "post", op("cancelExecutionByBizKey", "按业务幂等键 (definitionKey + bizKey) 原子取消活跃 JobExecution",
                        JobPermission.EXECUTION_CANCEL.code(),
                        ref("CancelByBizKeyRequest"), true, ref("CancelByBizKeyResponse"), "200",
                        withTenantHeader(List.of()),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/executions/{id}/cancel", Map.of(
                "post", op("cancelExecution", "取消活跃 JobExecution", JobPermission.EXECUTION_CANCEL.code(), null, false,
                        ref("CancelExecutionResponse"), "200",
                        withTenantHeader(List.of(pathParam("id"))),
                        List.of("401", "403", "404"))
        ));
        paths.put("/executions/{id}/rerun", Map.of(
                "post", op("rerunExecution", "人工重跑并派生全新不可变 JobExecution", JobPermission.EXECUTION_TRIGGER.code(),
                        ref("RerunExecutionRequest"), false, ref("RerunExecutionResponse"), "201",
                        withTenantHeader(List.of(pathParam("id"))),
                        List.of("400", "401", "403", "404", "409"))
        ));
        paths.put("/executions/{id}/logs", Map.of(
                "get", op("listExecutionLogs", "按 (attempt, seq) 游标分页查询执行结构化日志", JobPermission.LOG_READ.code(),
                        null, false, ref("ExecutionLogPageResponse"), "200",
                        withTenantHeader(List.of(pathParam("id"),
                                queryParam("attempt", "integer", false),
                                queryParam("afterSeq", "integer", false),
                                queryParam("limit", "integer", false))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/executions/{id}/logs/stream", Map.of(
                "get", opWithMediaType("streamExecutionLogs",
                        "原生鉴权 SSE 实时执行日志流（支持 Last-Event-ID 断点续传与终态收口）",
                        JobPermission.LOG_READ.code(),
                        null, false, Map.of("type", "string"), "text/event-stream", "200",
                        withTenantHeader(List.of(pathParam("id"),
                                headerParam("Last-Event-ID", false, "断点游标，格式为 <attempt>:<seq>"))),
                        List.of("400", "401", "403", "404", "501", "503"),
                        Map.of("x-sse-events", buildSseEventsSpec()))
        ));
        paths.put("/logs/search", Map.of(
                "get", op("searchLogs",
                        "跨 JobExecution 全局全文日志检索（需装配 ES/ClickHouse SearchableJobLogStore，强收口租户与 allowedWorkerGroups）",
                        JobPermission.LOG_READ.code(),
                        null, false, pageOf("LogSearchHitResponse"), "200",
                        withTenantHeader(List.of(
                                queryParam("keyword", "string", false),
                                queryParam("definitionKey", "string", false),
                                queryParam("workerGroup", "string", false),
                                queryEnumParam("level", false,
                                        Arrays.stream(LogLevel.values()).map(Enum::name).toList()),
                                queryParam("from", "string", false),
                                queryParam("to", "string", false),
                                queryParam("page", "integer", false),
                                queryParam("size", "integer", false))),
                        List.of("400", "401", "403", "501", "503"))
        ));

        Map<String, Object> workflowsOps = new LinkedHashMap<>();
        workflowsOps.put("get", op("listWorkflows", "分页检索 WorkflowDefinition（按 allowedWorkerGroups 全包含过滤）",
                JobPermission.READ.code(), null, false, pageOf("WorkflowDefinitionResponse"), "200",
                withTenantHeader(List.of(
                        queryParam("keyword", "string", false),
                        queryEnumParam("triggerType", false, List.of("CRON", "MANUAL")),
                        queryParam("enabled", "boolean", false),
                        queryParam("page", "integer", false),
                        queryParam("size", "integer", false))),
                List.of("400", "401", "403")));
        workflowsOps.put("post", op("createWorkflow", "新建 WorkflowDefinition 并同事务记录 CREATE 修订",
                JobPermission.DEFINITION_WRITE.code(),
                ref("CreateWorkflowRequest"), true, ref("WorkflowDefinitionResponse"), "201",
                withTenantHeader(List.of()),
                List.of("400", "401", "403", "409")));
        paths.put("/workflows", workflowsOps);

        paths.put("/workflows/validate", Map.of(
                "post", op("validateWorkflowDag", "静态预校验工作流 DAG 结构、Kahn 防环、条件引擎与同租户引用",
                        JobPermission.READ.code(),
                        ref("ValidateWorkflowDagRequest"), true, ref("ValidateWorkflowDagResponse"), "200",
                        withTenantHeader(List.of()),
                        List.of("400", "401", "403"))
        ));

        Map<String, Object> workflowItemOps = new LinkedHashMap<>();
        workflowItemOps.put("get", op("getWorkflow", "查询单个 WorkflowDefinition 详情（含拓扑与涉及工作组）",
                JobPermission.READ.code(), null, false, ref("WorkflowDefinitionResponse"), "200",
                withTenantHeader(List.of(pathParam("key"))),
                List.of("400", "401", "403", "404")));
        workflowItemOps.put("put", op("updateWorkflow", "基于乐观锁更新 WorkflowDefinition 并追加 UPDATE 修订",
                JobPermission.DEFINITION_WRITE.code(),
                ref("UpdateWorkflowRequest"), true, ref("WorkflowDefinitionResponse"), "200",
                withTenantHeader(List.of(pathParam("key"))),
                List.of("400", "401", "403", "404", "409")));
        workflowItemOps.put("delete", op("deleteWorkflow", "原子删除无活跃运行实例的 WorkflowDefinition",
                JobPermission.DEFINITION_WRITE.code(), null, false, null, "204",
                withTenantHeader(List.of(pathParam("key"))),
                List.of("400", "401", "403", "404", "409")));
        paths.put("/workflows/{key}", workflowItemOps);

        paths.put("/workflows/{key}/enable", Map.of(
                "post", op("enableWorkflow", "启用 WorkflowDefinition、重算下次触发时刻并追加 ENABLE 修订",
                        JobPermission.DEFINITION_WRITE.code(),
                        ref("ToggleWorkflowRequest"), false, ref("WorkflowDefinitionResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/workflows/{key}/disable", Map.of(
                "post", op("disableWorkflow", "停用 WorkflowDefinition 并追加 DISABLE 修订",
                        JobPermission.DEFINITION_WRITE.code(),
                        ref("ToggleWorkflowRequest"), false, ref("WorkflowDefinitionResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/workflows/{key}/revisions", Map.of(
                "get", op("listWorkflowRevisions", "分页查询 WorkflowDefinition 变更修订历史与字段/DAG 联合 Diff",
                        JobPermission.READ.code(), null, false, pageOf("WorkflowRevisionSummaryResponse"), "200",
                        withTenantHeader(List.of(
                                pathParam("key"),
                                queryEnumParam("action", false, List.of("CREATE", "UPDATE", "ENABLE", "DISABLE", "ROLLBACK")),
                                queryParam("page", "integer", false),
                                queryParam("size", "integer", false))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/workflows/{key}/revisions/{revisionNo}", Map.of(
                "get", op("getWorkflowRevision", "查询单条 WorkflowRevision 完整受管配置与拓扑快照及联合 Diff",
                        JobPermission.READ.code(), null, false, ref("WorkflowRevisionDetailResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"), pathParam("revisionNo", "integer"))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/workflows/{key}/revisions/{revisionNo}/rollback", Map.of(
                "post", op("rollbackWorkflow", "基于乐观锁一键追加式回滚 WorkflowDefinition 至历史版本",
                        JobPermission.DEFINITION_WRITE.code(),
                        ref("RollbackWorkflowRequest"), false, ref("RollbackWorkflowResponse"), "200",
                        withTenantHeader(List.of(pathParam("key"), pathParam("revisionNo", "integer"))),
                        List.of("400", "401", "403", "404", "409"))
        ));
        paths.put("/workflows/{key}/trigger", Map.of(
                "post", op("triggerWorkflow", "手动触发一次 WorkflowRun 并固化瞬时 DAG 快照",
                        JobPermission.EXECUTION_TRIGGER.code(),
                        ref("TriggerWorkflowApiRequest"), false, ref("WorkflowRunResponse"), "201",
                        withTenantHeader(List.of(pathParam("key"))),
                        List.of("400", "401", "403", "404", "409"))
        ));

        paths.put("/workflow-runs", Map.of(
                "get", op("listWorkflowRuns", "分页倒序查询 WorkflowRun 历史（按 allowedWorkerGroups 全包含过滤）",
                        JobPermission.READ.code(), null, false, pageOf("WorkflowRunResponse"), "200",
                        withTenantHeader(List.of(
                                queryParam("workflowKey", "string", false),
                                queryEnumParam("status", false, List.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "CANCELLED", "DISCARDED")),
                                queryParam("bizKey", "string", false),
                                queryParam("page", "integer", false),
                                queryParam("size", "integer", false))),
                        List.of("400", "401", "403"))
        ));
        paths.put("/workflow-runs/cancel-by-biz-key", Map.of(
                "post", op("cancelWorkflowRunByBizKey", "按活跃业务幂等键 (workflowKey + bizKey) 原子取消 WorkflowRun",
                        JobPermission.EXECUTION_CANCEL.code(),
                        ref("CancelWorkflowRunByBizKeyRequest"), true, ref("CancelWorkflowRunByBizKeyResponse"), "200",
                        withTenantHeader(List.of()),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/workflow-runs/{runId}", Map.of(
                "get", op("getWorkflowRunDetail", "查询单次 WorkflowRun 及全量 WorkflowNodeRun 节点状态详情",
                        JobPermission.READ.code(), null, false, ref("WorkflowRunDetailResponse"), "200",
                        withTenantHeader(List.of(pathParam("runId"))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/workflow-runs/{runId}/cancel", Map.of(
                "post", op("cancelWorkflowRun", "人工中止指定 WorkflowRun 并级联取消挂起节点与在途子执行",
                        JobPermission.EXECUTION_CANCEL.code(), null, false, ref("CancelWorkflowRunResponse"), "200",
                        withTenantHeader(List.of(pathParam("runId"))),
                        List.of("400", "401", "403", "404"))
        ));
        paths.put("/workflow-runs/{runId}/resume", Map.of(
                "post", op("resumeWorkflowRun", "面向终态 WorkflowRun 执行不可变派生式断点续跑",
                        JobPermission.EXECUTION_TRIGGER.code(),
                        ref("ResumeWorkflowRunRequest"), false, ref("ResumeWorkflowRunResponse"), "201",
                        withTenantHeader(List.of(pathParam("runId"))),
                        List.of("400", "401", "403", "404", "409"))
        ));

        return paths;
    }

    private Map<String, Object> buildComponents() {
        Map<String, Object> schemas = new LinkedHashMap<>();
        schemas.put("BootstrapResponse", schemaOf(BootstrapResponse.class));
        schemas.put("OverviewMetricsResponse", schemaOf(OverviewMetricsResponse.class));
        schemas.put("HandlerSummaryResponse", schemaOf(HandlerSummaryResponse.class));
        schemas.put("JobDefinitionResponse", schemaOf(JobDefinitionResponse.class));
        schemas.put("CreateDefinitionRequest", schemaOf(CreateDefinitionRequest.class));
        schemas.put("UpdateDefinitionRequest", schemaOf(UpdateDefinitionRequest.class));
        schemas.put("BatchToggleDefinitionsRequest", schemaOf(BatchToggleDefinitionsRequest.class));
        schemas.put("BatchToggleDefinitionsResponse", schemaOf(BatchToggleDefinitionsResponse.class));
        schemas.put("JobExecutionResponse", schemaOf(JobExecutionResponse.class));
        schemas.put("ExecutionChildrenResponse", schemaOf(ExecutionChildrenResponse.class));
        schemas.put("ExecutionShardsResponse", schemaOf(ExecutionShardsResponse.class));
        schemas.put("TriggerDefinitionRequest", schemaOf(TriggerDefinitionRequest.class));
        schemas.put("RerunExecutionRequest", schemaOf(RerunExecutionRequest.class));
        schemas.put("RerunExecutionResponse", schemaOf(RerunExecutionResponse.class));
        schemas.put("ResumeShardingExecutionRequest", schemaOf(ResumeShardingExecutionRequest.class));
        schemas.put("ResumeShardingExecutionResponse", schemaOf(ResumeShardingExecutionResponse.class));
        schemas.put("CancelExecutionResponse", schemaOf(CancelExecutionResponse.class));
        schemas.put("CancelByBizKeyRequest", schemaOf(CancelByBizKeyRequest.class));
        schemas.put("CancelByBizKeyResponse", schemaOf(CancelByBizKeyResponse.class));
        schemas.put("ExecutionLogItemResponse", schemaOf(ExecutionLogItemResponse.class));
        schemas.put("ExecutionLogPageResponse", schemaOf(ExecutionLogPageResponse.class));
        schemas.put("ExecutionLogHeartbeatEvent", schemaOf(ExecutionLogHeartbeatEvent.class));
        schemas.put("ExecutionLogEndEvent", schemaOf(ExecutionLogEndEvent.class));
        schemas.put("LogSearchHitResponse", schemaOf(LogSearchHitResponse.class));
        schemas.put("DefinitionSchemaResponse", schemaOf(DefinitionSchemaResponse.class));
        schemas.put("DefinitionRevisionSummaryResponse", schemaOf(DefinitionRevisionSummaryResponse.class));
        schemas.put("DefinitionRevisionDetailResponse", schemaOf(DefinitionRevisionDetailResponse.class));
        schemas.put("RollbackDefinitionRequest", schemaOf(RollbackDefinitionRequest.class));
        schemas.put("RollbackDefinitionResponse", schemaOf(RollbackDefinitionResponse.class));
        schemas.put("CronPreviewRequest", schemaOf(CronPreviewRequest.class));
        schemas.put("CronPreviewResponse", schemaOf(CronPreviewResponse.class));
        schemas.put("ExclusionCalendarResponse", schemaOf(ExclusionCalendarResponse.class));
        schemas.put("CreateCalendarRequest", schemaOf(CreateCalendarRequest.class));
        schemas.put("UpdateCalendarRequest", schemaOf(UpdateCalendarRequest.class));
        schemas.put("CalendarExportResponse", schemaOf(CalendarExportResponse.class));
        schemas.put("ImportCalendarsRequest", schemaOf(ImportCalendarsRequest.class));
        schemas.put("ImportCalendarsResponse", schemaOf(ImportCalendarsResponse.class));
        schemas.put("WorkerNodeResponse", schemaOf(WorkerNodeResponse.class));
        schemas.put("WorkerNodeDetailResponse", schemaOf(WorkerNodeDetailResponse.class));
        schemas.put("CleanupOfflineNodesResponse", schemaOf(CleanupOfflineNodesResponse.class));
        schemas.put("CreateWorkflowRequest", schemaOf(CreateWorkflowRequest.class));
        schemas.put("UpdateWorkflowRequest", schemaOf(UpdateWorkflowRequest.class));
        schemas.put("ToggleWorkflowRequest", schemaOf(ToggleWorkflowRequest.class));
        schemas.put("ValidateWorkflowDagRequest", schemaOf(ValidateWorkflowDagRequest.class));
        schemas.put("ValidateWorkflowDagResponse", schemaOf(ValidateWorkflowDagResponse.class));
        schemas.put("WorkflowDefinitionResponse", schemaOf(WorkflowDefinitionResponse.class));
        schemas.put("WorkflowRevisionSummaryResponse", schemaOf(WorkflowRevisionSummaryResponse.class));
        schemas.put("WorkflowRevisionDetailResponse", schemaOf(WorkflowRevisionDetailResponse.class));
        schemas.put("RollbackWorkflowRequest", schemaOf(RollbackWorkflowRequest.class));
        schemas.put("RollbackWorkflowResponse", schemaOf(RollbackWorkflowResponse.class));
        schemas.put("TriggerWorkflowApiRequest", schemaOf(TriggerWorkflowApiRequest.class));
        schemas.put("WorkflowRunResponse", schemaOf(WorkflowRunResponse.class));
        schemas.put("WorkflowNodeRunResponse", schemaOf(WorkflowNodeRunResponse.class));
        schemas.put("WorkflowRunDetailResponse", schemaOf(WorkflowRunDetailResponse.class));
        schemas.put("CancelWorkflowRunResponse", schemaOf(CancelWorkflowRunResponse.class));
        schemas.put("CancelWorkflowRunByBizKeyRequest", schemaOf(CancelWorkflowRunByBizKeyRequest.class));
        schemas.put("CancelWorkflowRunByBizKeyResponse", schemaOf(CancelWorkflowRunByBizKeyResponse.class));
        schemas.put("ResumeWorkflowRunRequest", schemaOf(ResumeWorkflowRunRequest.class));
        schemas.put("ResumeWorkflowRunResponse", schemaOf(ResumeWorkflowRunResponse.class));
        schemas.put("ProblemDetail", problemDetailSchema());

        Map<String, Object> securitySchemes = new LinkedHashMap<>();
        securitySchemes.put("bearerAuth", Map.of("type", "http", "scheme", "bearer"));
        securitySchemes.put("tenantHeader", Map.of("type", "apiKey", "in", "header", "name", tenantHeader));

        Map<String, Object> components = new LinkedHashMap<>();
        components.put("schemas", schemas);
        components.put("securitySchemes", securitySchemes);
        return components;
    }

    @SuppressWarnings("unchecked")
    private Object schemaOf(Class<?> type) {
        try {
            String raw = schemaGenerator.generateSchema(type);
            JsonNode node = objectMapper.readTree(raw);
            Map<String, Object> schemaMap = objectMapper.convertValue(node, Map.class);
            // 当单一 DTO 多次复用同一子类型/枚举时，victools 会生成本地 $defs 与 #/$defs/ 引用；
            // 嵌入 OpenAPI components.schemas 后根文档并无 $defs，须就地展开避免 openapi-typescript 解析悬空 $ref
            Object rawDefs = schemaMap.remove("$defs");
            if (rawDefs instanceof Map<?, ?> defsMap && !defsMap.isEmpty()) {
                return inlineLocalDefs(schemaMap, (Map<String, Object>) defsMap, new HashSet<>());
            }
            return schemaMap;
        } catch (Exception ex) {
            throw new IllegalStateException("推导 OpenAPI Schema 失败: " + type.getName(), ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object inlineLocalDefs(Object node, Map<String, Object> defs, Set<String> visiting) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = (Map<String, Object>) rawMap;
            Object refObj = map.get("$ref");
            if (refObj instanceof String ref && ref.startsWith("#/$defs/")) {
                String defName = ref.substring("#/$defs/".length());
                Object target = defs.get(defName);
                if (target != null && visiting.add(defName)) {
                    try {
                        Object resolved = inlineLocalDefs(target, defs, visiting);
                        if (map.size() == 1) {
                            return resolved;
                        }
                        Map<String, Object> merged = new LinkedHashMap<>();
                        if (resolved instanceof Map<?, ?> resolvedMap) {
                            merged.putAll((Map<String, Object>) resolvedMap);
                        }
                        for (Map.Entry<String, Object> entry : map.entrySet()) {
                            if (!"$ref".equals(entry.getKey())) {
                                merged.put(entry.getKey(), inlineLocalDefs(entry.getValue(), defs, visiting));
                            }
                        }
                        return merged;
                    } finally {
                        visiting.remove(defName);
                    }
                }
            }
            Map<String, Object> copy = new LinkedHashMap<>(map.size());
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                copy.put(entry.getKey(), inlineLocalDefs(entry.getValue(), defs, visiting));
            }
            return copy;
        }
        if (node instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(inlineLocalDefs(item, defs, visiting));
            }
            return copy;
        }
        return node;
    }

    private static Map<String, Object> problemDetailSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("type", Map.of("type", "string"));
        props.put("title", Map.of("type", "string"));
        props.put("status", Map.of("type", "integer"));
        props.put("detail", Map.of("type", "string"));
        props.put("instance", Map.of("type", "string"));
        props.put("code", Map.of("type", "string"));
        props.put("requiredPermission", Map.of("type", "string"));
        props.put("workerGroup", Map.of("type", "string"));
        return Map.of("type", "object", "properties", props);
    }

    private static Map<String, Object> op(String operationId,
                                          String summary,
                                          String requiredPermission,
                                          Map<String, Object> requestSchema,
                                          boolean requestRequired,
                                          Map<String, Object> responseSchema,
                                          String successStatus,
                                          List<Map<String, Object>> parameters,
                                          List<String> errorStatuses) {
        return opWithMediaType(operationId, summary, requiredPermission, requestSchema, requestRequired,
                responseSchema, "application/json", successStatus, parameters, errorStatuses, Map.of());
    }

    private static Map<String, Object> opWithMediaType(String operationId,
                                                       String summary,
                                                       String requiredPermission,
                                                       Map<String, Object> requestSchema,
                                                       boolean requestRequired,
                                                       Map<String, Object> responseSchema,
                                                       String responseContentType,
                                                       String successStatus,
                                                       List<Map<String, Object>> parameters,
                                                       List<String> errorStatuses,
                                                       Map<String, Object> extensions) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("operationId", operationId);
        op.put("summary", summary);
        op.put("x-required-permission", requiredPermission);
        op.putAll(extensions);
        if (!parameters.isEmpty()) {
            op.put("parameters", parameters);
        }
        if (requestSchema != null) {
            op.put("requestBody", Map.of(
                    "required", requestRequired,
                    "content", Map.of("application/json", Map.of("schema", requestSchema))
            ));
        }
        Map<String, Object> responses = new LinkedHashMap<>();
        if (responseSchema == null) {
            responses.put(successStatus, Map.of("description", "操作成功"));
        } else {
            responses.put(successStatus, Map.of(
                    "description", "操作成功",
                    "content", Map.of(responseContentType, Map.of("schema", responseSchema))
            ));
        }
        Map<String, Object> problemRef = Map.of(
                "description", "RFC 9457 Problem Details",
                "content", Map.of("application/problem+json", Map.of("schema", ref("ProblemDetail")))
        );
        for (String status : errorStatuses) {
            responses.put(status, problemRef);
        }
        op.put("responses", responses);
        return op;
    }

    private static Map<String, Object> buildSseEventsSpec() {
        Map<String, Object> events = new LinkedHashMap<>();
        events.put("log", Map.of(
                "idFormat", "<attempt>:<seq>",
                "description", "单条结构化执行日志增量帧",
                "schema", ref("ExecutionLogItemResponse")
        ));
        events.put("heartbeat", Map.of(
                "description", "保活心跳帧（默认每 15s 发送，不含 id 字段）",
                "schema", ref("ExecutionLogHeartbeatEvent")
        ));
        events.put("end", Map.of(
                "description", "任务进入终态且剩余日志排空后的收口帧（不含 id 字段）",
                "schema", ref("ExecutionLogEndEvent")
        ));
        return events;
    }

    private List<Map<String, Object>> withTenantHeader(List<Map<String, Object>> params) {
        List<Map<String, Object>> result = new ArrayList<>(params.size() + 1);
        result.addAll(params);
        result.add(Map.of(
                "name", tenantHeader,
                "in", "header",
                "required", false,
                "description", "可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin）",
                "schema", Map.of("type", "string")
        ));
        return result;
    }

    private static Map<String, Object> ref(String name) {
        return Map.of("$ref", "#/components/schemas/" + name);
    }

    private static Map<String, Object> arrayOf(Map<String, Object> itemSchema) {
        return Map.of("type", "array", "items", itemSchema);
    }

    private static Map<String, Object> pageOf(String itemSchemaName) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("page", Map.of("type", "integer"));
        props.put("size", Map.of("type", "integer"));
        props.put("total", Map.of("type", "integer"));
        props.put("items", arrayOf(ref(itemSchemaName)));
        return Map.of("type", "object", "properties", props);
    }

    private static Map<String, Object> pathParam(String name) {
        return pathParam(name, "string");
    }

    private static Map<String, Object> pathParam(String name, String type) {
        return Map.of("name", name, "in", "path", "required", true, "schema", Map.of("type", type));
    }

    private static Map<String, Object> queryParam(String name, String type, boolean required) {
        return Map.of("name", name, "in", "query", "required", required, "schema", Map.of("type", type));
    }

    private static Map<String, Object> queryEnumParam(String name, boolean required, List<String> enumValues) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "string");
        schema.put("enum", enumValues);
        return Map.of("name", name, "in", "query", "required", required, "schema", schema);
    }

    private static Map<String, Object> headerParam(String name, boolean required, String description) {
        return Map.of(
                "name", name,
                "in", "header",
                "required", required,
                "description", description,
                "schema", Map.of("type", "string")
        );
    }
}
