package io.github.atengk.job.admin.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.web.AdminCalendarController;
import io.github.atengk.job.admin.web.AdminDefinitionController;
import io.github.atengk.job.admin.web.AdminExecutionController;
import io.github.atengk.job.admin.web.AdminSystemController;
import io.github.atengk.job.admin.web.AdminWorkflowController;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OpenAPI 3.1.0 契约零漂移守门测试：校验导出文件与构建器逐字节一致且覆盖全部控制器端点。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class AdminOpenApiContractTest {

    private static final List<Class<?>> CONTROLLERS = List.of(
            AdminSystemController.class,
            AdminDefinitionController.class,
            AdminCalendarController.class,
            AdminExecutionController.class,
            AdminWorkflowController.class
    );

    @Test
    void matchesCommittedOpenApiSpecAndCoversAllControllerEndpoints() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        String generated = new AdminOpenApiDocumentBuilder(mapper, "1.1.0").buildJson();
        assertThat(generated).doesNotContain("\r");

        JsonNode root = mapper.readTree(generated);
        assertThat(root.path("openapi").asText()).isEqualTo("3.1.0");
        assertThat(root.path("jsonSchemaDialect").asText())
                .isEqualTo("https://json-schema.org/draft/2020-12/schema");
        assertThat(root.path("components").path("schemas").has("ProblemDetail")).isTrue();
        assertThat(root.path("components").path("schemas")
                .path("BootstrapResponse").path("properties").path("capabilities")
                .path("properties").has("celExpression")).isTrue();
        assertThat(root.path("components").path("schemas")
                .path("BootstrapResponse").path("properties").path("capabilities")
                .path("properties").has("logSearch")).isTrue();
        assertThat(root.path("components").path("schemas")
                .path("BootstrapResponse").path("properties").path("capabilities")
                .path("properties").has("accessTokens")).isTrue();
        assertThat(root.path("components").path("schemas")
                .path("OverviewMetricsResponse").path("properties").path("successRate")
                .path("description").asText()).contains("SUCCEEDED / (SUCCEEDED + FAILED)");
        assertThat(root.path("components").path("securitySchemes").has("bearerAuth")).isTrue();
        JsonNode permsNode = root.path("x-permissions");
        for (JobPermission permission : JobPermission.values()) {
            assertThat(permsNode.has(permission.code()))
                    .as("OpenAPI x-permissions 缺少权限码: %s", permission.code())
                    .isTrue();
        }

        Set<String> documentedOps = new LinkedHashSet<>();
        JsonNode paths = root.path("paths");
        paths.fields().forEachRemaining(entry -> {
            String path = entry.getKey();
            entry.getValue().fieldNames().forEachRemaining(httpMethod ->
                    documentedOps.add(httpMethod.toUpperCase() + " " + path));
        });

        Set<String> controllerOps = collectControllerOperations();
        assertThat(controllerOps).hasSize(58);
        assertThat(documentedOps).containsExactlyInAnyOrderElementsOf(controllerOps);
        assertThat(JobPermission.values()).hasSize(6);

        JsonNode revList = paths.path("/definitions/{key}/revisions").path("get");
        assertThat(revList.path("x-required-permission").asText()).isEqualTo(JobPermission.READ.code());
        JsonNode revDetail = paths.path("/definitions/{key}/revisions/{revisionNo}").path("get");
        assertThat(revDetail.path("x-required-permission").asText()).isEqualTo(JobPermission.READ.code());
        JsonNode revRollback = paths.path("/definitions/{key}/revisions/{revisionNo}/rollback").path("post");
        assertThat(revRollback.path("x-required-permission").asText()).isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(root.path("components").path("schemas").has("DefinitionRevisionSummaryResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("DefinitionRevisionDetailResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("RollbackDefinitionRequest")).isTrue();
        assertThat(root.path("components").path("schemas").has("RollbackDefinitionResponse")).isTrue();

        JsonNode calendarsGet = paths.path("/calendars").path("get");
        assertThat(calendarsGet.path("x-required-permission").asText()).isEqualTo(JobPermission.READ.code());
        JsonNode calendarsPost = paths.path("/calendars").path("post");
        assertThat(calendarsPost.path("x-required-permission").asText()).isEqualTo(JobPermission.DEFINITION_WRITE.code());
        JsonNode calendarsImport = paths.path("/calendars/import").path("post");
        assertThat(calendarsImport.path("x-required-permission").asText()).isEqualTo(JobPermission.DEFINITION_WRITE.code());
        JsonNode calendarsExport = paths.path("/calendars/export").path("get");
        assertThat(calendarsExport.path("x-required-permission").asText()).isEqualTo(JobPermission.READ.code());
        assertThat(root.path("components").path("schemas").has("ExclusionCalendarResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("CalendarExportResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("ImportCalendarsRequest")).isTrue();
        assertThat(root.path("components").path("schemas").path("CronPreviewRequest").path("properties").has("calendarKey")).isTrue();
        assertThat(root.path("components").path("schemas").path("CronPreviewResponse").path("properties").has("calendarKey")).isTrue();
        assertThat(root.path("components").path("schemas").path("CronPreviewResponse").path("properties").has("truncated")).isTrue();

        JsonNode childrenGet = paths.path("/executions/{id}/children").path("get");
        assertThat(childrenGet.path("x-required-permission").asText()).isEqualTo(JobPermission.READ.code());
        assertThat(root.path("components").path("schemas").has("ExecutionChildrenResponse")).isTrue();
        JsonNode shardsGet = paths.path("/executions/{id}/shards").path("get");
        assertThat(shardsGet.path("x-required-permission").asText()).isEqualTo(JobPermission.READ.code());
        JsonNode resumeFailedShardsPost = paths.path("/executions/{id}/resume-failed-shards").path("post");
        assertThat(resumeFailedShardsPost.path("x-required-permission").asText())
                .isEqualTo(JobPermission.EXECUTION_TRIGGER.code());
        assertThat(root.path("components").path("schemas").has("ExecutionShardsResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("ResumeShardingExecutionRequest")).isTrue();
        assertThat(root.path("components").path("schemas").has("ResumeShardingExecutionResponse")).isTrue();
        assertThat(root.path("components").path("schemas").path("CreateDefinitionRequest").path("properties").has("executionMode")).isTrue();
        assertThat(root.path("components").path("schemas").path("CreateDefinitionRequest").path("properties").has("shardMaxConcurrency")).isTrue();
        assertThat(root.path("components").path("schemas").path("CreateDefinitionRequest").path("properties").has("shardFailFast")).isTrue();
        assertThat(root.path("components").path("schemas").path("CreateDefinitionRequest").path("properties").has("shardReduceOnPartialFailure")).isTrue();
        assertThat(root.path("components").path("schemas").path("UpdateDefinitionRequest").path("properties").has("executionMode")).isTrue();
        assertThat(root.path("components").path("schemas").path("UpdateDefinitionRequest").path("properties").has("shardMaxConcurrency")).isTrue();
        assertThat(root.path("components").path("schemas").path("UpdateDefinitionRequest").path("properties").has("shardFailFast")).isTrue();
        assertThat(root.path("components").path("schemas").path("UpdateDefinitionRequest").path("properties").has("shardReduceOnPartialFailure")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobDefinitionResponse").path("properties").has("executionMode")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobDefinitionResponse").path("properties").has("shardMaxConcurrency")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobDefinitionResponse").path("properties").has("shardFailFast")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobDefinitionResponse").path("properties").has("shardReduceOnPartialFailure")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobDefinitionResponse").path("properties").has("groupOnlineWorkerCount")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobExecutionResponse").path("properties").has("executionKind")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobExecutionResponse").path("properties").has("outputJson")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobExecutionResponse").path("properties").has("shardIndex")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobExecutionResponse").path("properties").has("shardTotal")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobExecutionResponse").path("properties").has("resumedFromExecutionId")).isTrue();
        assertThat(root.path("components").path("schemas").path("JobExecutionResponse").path("properties").has("reusedSnapshot")).isTrue();
        assertThat(paths.path("/executions").path("get").path("parameters").toString())
                .contains("executionKind")
                .contains("topLevelOnly")
                .contains("leaseOwner");
        assertThat(root.path("components").path("schemas").path("WorkerNodeResponse").path("properties").has("transportMode")).isTrue();
        assertThat(root.path("components").path("schemas").path("WorkerNodeResponse").path("properties").has("offlineReason")).isTrue();
        assertThat(root.path("components").path("schemas").path("WorkerNodeResponse").path("properties").has("runtimeMetadata")).isTrue();
        assertThat(root.path("components").path("schemas").path("WorkerNodeResponse").path("properties").has("serverTimeMs")).isTrue();
        assertThat(root.path("components").path("schemas").path("BootstrapResponse").path("properties").has("serverTimeMs")).isTrue();
        assertThat(root.path("components").path("schemas").has("WorkerNodeDetailResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("CleanupOfflineNodesResponse")).isTrue();
        assertThat(paths.path("/nodes/{nodeId}").path("get").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/nodes/{nodeId}").path("delete").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(paths.path("/nodes/offline").path("delete").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());

        JsonNode cancelByBizKey = paths.path("/executions/cancel-by-biz-key").path("post");
        assertThat(cancelByBizKey.path("x-required-permission").asText()).isEqualTo(JobPermission.EXECUTION_CANCEL.code());
        JsonNode batchEnable = paths.path("/definitions/batch-enable").path("post");
        assertThat(batchEnable.path("x-required-permission").asText()).isEqualTo(JobPermission.DEFINITION_WRITE.code());
        JsonNode batchDisable = paths.path("/definitions/batch-disable").path("post");
        assertThat(batchDisable.path("x-required-permission").asText()).isEqualTo(JobPermission.DEFINITION_WRITE.code());

        JsonNode logsGet = paths.path("/executions/{id}/logs").path("get");
        assertThat(logsGet.path("x-required-permission").asText()).isEqualTo(JobPermission.LOG_READ.code());
        JsonNode logsStream = paths.path("/executions/{id}/logs/stream").path("get");
        assertThat(logsStream.path("x-required-permission").asText()).isEqualTo(JobPermission.LOG_READ.code());
        assertThat(logsStream.path("responses").path("200").path("content").has("text/event-stream")).isTrue();
        assertThat(logsStream.path("responses").has("501")).isTrue();
        assertThat(logsStream.path("responses").has("503")).isTrue();
        assertThat(logsStream.path("parameters").toString()).contains("Last-Event-ID");
        assertThat(logsStream.path("x-sse-events").has("log")).isTrue();
        assertThat(logsStream.path("x-sse-events").has("heartbeat")).isTrue();
        assertThat(logsStream.path("x-sse-events").has("end")).isTrue();

        JsonNode logsSearch = paths.path("/logs/search").path("get");
        assertThat(logsSearch.path("x-required-permission").asText()).isEqualTo(JobPermission.LOG_READ.code());
        assertThat(logsSearch.path("responses").has("501")).isTrue();
        assertThat(logsSearch.path("responses").has("503")).isTrue();
        JsonNode levelEnum = null;
        for (JsonNode param : logsSearch.path("parameters")) {
            if ("level".equals(param.path("name").asText())) {
                levelEnum = param.path("schema").path("enum");
            }
        }
        assertThat(levelEnum).isNotNull();
        assertThat(levelEnum.toString()).isEqualTo("[\"INFO\",\"WARN\",\"ERROR\",\"SYSTEM\"]");
        assertThat(root.path("components").path("schemas").has("LogSearchHitResponse")).isTrue();

        assertThat(paths.path("/workflows").path("get").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/workflows").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(paths.path("/workflows/validate").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/workflows/{key}").path("get").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/workflows/{key}").path("put").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(paths.path("/workflows/{key}").path("delete").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(paths.path("/workflows/{key}/enable").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(paths.path("/workflows/{key}/disable").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(paths.path("/workflows/{key}/revisions").path("get").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/workflows/{key}/revisions/{revisionNo}").path("get").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/workflows/{key}/revisions/{revisionNo}/rollback").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.DEFINITION_WRITE.code());
        assertThat(paths.path("/workflows/{key}/trigger").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.EXECUTION_TRIGGER.code());
        assertThat(paths.path("/workflow-runs").path("get").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/workflow-runs/cancel-by-biz-key").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.EXECUTION_CANCEL.code());
        assertThat(paths.path("/workflow-runs/{runId}").path("get").path("x-required-permission").asText())
                .isEqualTo(JobPermission.READ.code());
        assertThat(paths.path("/workflow-runs/{runId}/cancel").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.EXECUTION_CANCEL.code());
        assertThat(paths.path("/workflow-runs/{runId}/resume").path("post").path("x-required-permission").asText())
                .isEqualTo(JobPermission.EXECUTION_TRIGGER.code());
        assertThat(root.path("components").path("schemas").has("WorkflowDefinitionResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("WorkflowRevisionSummaryResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("WorkflowRevisionDetailResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("WorkflowRunResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("WorkflowRunDetailResponse")).isTrue();
        assertThat(root.path("components").path("schemas").has("ResumeWorkflowRunRequest")).isTrue();
        assertThat(root.path("components").path("schemas").has("ResumeWorkflowRunResponse")).isTrue();

        Path specPath = resolveSpecPath();
        assertThat(Files.exists(specPath))
                .as("缺少静态契约文件: %s", specPath.toAbsolutePath())
                .isTrue();
        String committed = Files.readString(specPath, StandardCharsets.UTF_8);
        assertThat(committed).doesNotContain("\r");
        assertThat(generated).isEqualTo(committed);
    }

    private static Set<String> collectControllerOperations() {
        Set<String> ops = new LinkedHashSet<>();
        for (Class<?> controller : CONTROLLERS) {
            for (Method method : controller.getDeclaredMethods()) {
                GetMapping get = method.getAnnotation(GetMapping.class);
                if (get != null) {
                    addPaths(ops, "GET", get.value(), get.path());
                }
                PostMapping post = method.getAnnotation(PostMapping.class);
                if (post != null) {
                    addPaths(ops, "POST", post.value(), post.path());
                }
                PutMapping put = method.getAnnotation(PutMapping.class);
                if (put != null) {
                    addPaths(ops, "PUT", put.value(), put.path());
                }
                DeleteMapping del = method.getAnnotation(DeleteMapping.class);
                if (del != null) {
                    addPaths(ops, "DELETE", del.value(), del.path());
                }
            }
        }
        return ops;
    }

    private static void addPaths(Set<String> ops, String verb, String[] value, String[] path) {
        String[] targets = value.length > 0 ? value : path;
        for (String target : targets) {
            ops.add(verb + " " + target);
        }
    }

    private static Path resolveSpecPath() {
        Path direct = Path.of("docs/openapi/ateng-job-admin-v1.json");
        if (Files.exists(direct)) {
            return direct;
        }
        return Path.of("../docs/openapi/ateng-job-admin-v1.json");
    }
}
