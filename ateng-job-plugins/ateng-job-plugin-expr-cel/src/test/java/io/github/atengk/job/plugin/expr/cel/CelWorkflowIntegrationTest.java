package io.github.atengk.job.plugin.expr.cel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.engine.JobEngine;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工作流条件引擎与控制面端到端集成测试（测试金字塔接缝 1）：验证 {@code ateng-job-plugin-expr-cel}
 * 激活与关闭双态行为、{@code GET /bootstrap} 能力发现标志（{@code capabilities.celExpression}）、
 * {@code CEL + RULE_TREE} 双引擎协同工作流路由、保存期/运行期沙箱成本拦截以及插件停用时的
 * {@code EXPRESSION_ENGINE_UNAVAILABLE} 快速失败契约。
 *
 * @author Ateng
 * @since 2026-12-31
 */
class CelWorkflowIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @SpringBootApplication
    static class CelWorkflowTestApp {

        static final AtomicInteger VIP_CALLS = new AtomicInteger(0);
        static final AtomicInteger STANDARD_CALLS = new AtomicInteger(0);
        static final AtomicInteger FALLBACK_CALLS = new AtomicInteger(0);

        @Bean
        SimpleJobHandler riskScoringHandler() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "cel-risk-score";
                }

                @Override
                public JobResult execute(JobContext context) {
                    return JobResult.ok("scored", """
                            {
                              "riskScore": 15.5,
                              "approved": true,
                              "tags": ["finance", "vip-lane"],
                              "items": [
                                {"sku": "SKU-101", "price": 620.0},
                                {"sku": "SKU-202", "price": 480.0}
                              ]
                            }
                            """);
                }
            };
        }

        @Bean
        SimpleJobHandler vipRouteHandler() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "cel-vip-settle";
                }

                @Override
                public JobResult execute(JobContext context) {
                    VIP_CALLS.incrementAndGet();
                    return JobResult.ok("vip-settled", "{\"channel\":\"VIP\"}");
                }
            };
        }

        @Bean
        SimpleJobHandler standardRouteHandler() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "cel-standard-settle";
                }

                @Override
                public JobResult execute(JobContext context) {
                    STANDARD_CALLS.incrementAndGet();
                    return JobResult.ok("std-settled", "{\"channel\":\"STANDARD\"}");
                }
            };
        }

        @Bean
        SimpleJobHandler fallbackRouteHandler() {
            return new SimpleJobHandler() {
                @Override
                public String name() {
                    return "cel-fallback-audit";
                }

                @Override
                public JobResult execute(JobContext context) {
                    FALLBACK_CALLS.incrementAndGet();
                    return JobResult.ok("fallback-audited", "{\"channel\":\"FALLBACK\"}");
                }
            };
        }
    }

    @Test
    void enabledPluginExposesCapabilityRoutesDualEngineWorkflowAndEnforcesSandboxLimits() throws Exception {
        CelWorkflowTestApp.VIP_CALLS.set(0);
        CelWorkflowTestApp.STANDARD_CALLS.set(0);
        CelWorkflowTestApp.FALLBACK_CALLS.set(0);

        String dbUrl = "jdbc:h2:mem:cel_enabled_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        SpringApplication app = new SpringApplication(CelWorkflowTestApp.class);
        app.setDefaultProperties(Map.ofEntries(
                Map.entry("server.port", "0"),
                Map.entry("spring.datasource.url", dbUrl),
                Map.entry("spring.datasource.username", "sa"),
                Map.entry("spring.datasource.password", ""),
                Map.entry("ateng.job.console.enabled", "true"),
                Map.entry("ateng.job.scheduler.enabled", "true"),
                Map.entry("ateng.job.worker.enabled", "true"),
                Map.entry("ateng.job.scheduler.poll-interval", "50ms"),
                Map.entry("ateng.job.worker.poll-interval", "50ms"),
                Map.entry("ateng.job.expr.cel.enabled", "true"),
                Map.entry("ateng.job.expr.cel.max-comprehension-iterations", "25"),
                Map.entry("ateng.job.expr.cel.max-evaluation-steps", "500")
        ));

        HttpClient http = HttpClient.newHttpClient();
        try (ConfigurableApplicationContext ctx = app.run()) {
            int port = ctx.getBean(Environment.class).getProperty("local.server.port", Integer.class, 8080);
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            // 1. /bootstrap 暴露 capabilities.celExpression = true
            HttpResponse<String> bootstrapResp = send(http, "GET", base + "/bootstrap", null);
            assertThat(bootstrapResp.statusCode()).isEqualTo(200);
            JsonNode bootstrap = MAPPER.readTree(bootstrapResp.body());
            assertThat(bootstrap.path("capabilities").path("celExpression").asBoolean()).isTrue();

            // 2. 创建 CEL + RULE_TREE 双引擎协同工作流并执行
            String dualEngineCreateBody = """
                    {
                      "workflowKey": "wf-cel-dual-engine",
                      "name": "CEL 与 RULE_TREE 双引擎风控路由",
                      "triggerType": "MANUAL",
                      "dag": {
                        "nodes": [
                          {"id": "score", "name": "风控打分", "type": "TASK", "definitionKey": "cel-risk-score"},
                          {
                            "id": "route",
                            "name": "双引擎路由网关",
                            "type": "CONDITION",
                            "matchMode": "FIRST_MATCH",
                            "defaultTargetNodeId": "fallback",
                            "branches": [
                              {
                                "name": "vip-cel-branch",
                                "expressionType": "CEL",
                                "expression": "workflow.input.region.startsWith('cn-') && nodes.score.status == 'SUCCEEDED' && nodes.score.output.riskScore < 20 && 'vip-lane' in nodes.score.output.tags && nodes.score.output.items.exists(it, it.sku == 'SKU-101' && it.price > 500.0)",
                                "targetNodeId": "vip"
                              },
                              {
                                "name": "standard-rule-tree-branch",
                                "expressionType": "RULE_TREE",
                                "expression": "{\\"all\\":[{\\"path\\":\\"$.workflow.input.tier\\",\\"op\\":\\"==\\",\\"value\\":\\"STANDARD\\"}]}",
                                "targetNodeId": "standard"
                              }
                            ]
                          },
                          {"id": "vip", "name": "VIP 通道", "type": "TASK", "definitionKey": "cel-vip-settle"},
                          {"id": "standard", "name": "标准通道", "type": "TASK", "definitionKey": "cel-standard-settle"},
                          {"id": "fallback", "name": "兜底复核", "type": "TASK", "definitionKey": "cel-fallback-audit"}
                        ],
                        "edges": [
                          {"from": "score", "to": "route"},
                          {"from": "route", "to": "vip"},
                          {"from": "route", "to": "standard"},
                          {"from": "route", "to": "fallback"}
                        ]
                      }
                    }
                    """;
            HttpResponse<String> createResp = send(http, "POST", base + "/workflows", dualEngineCreateBody);
            assertThat(createResp.statusCode()).isEqualTo(201);

            // 触发命中 CEL 分支（vip 执行，standard 与 fallback 剪枝跳过）
            HttpResponse<String> triggerVipResp = send(http, "POST", base + "/workflows/wf-cel-dual-engine/trigger",
                    "{\"input\":{\"region\":\"cn-east-1\",\"tier\":\"STANDARD\"}}");
            assertThat(triggerVipResp.statusCode()).isEqualTo(201);
            String vipRunId = MAPPER.readTree(triggerVipResp.body()).path("id").asText();

            awaitEventually(() -> "SUCCEEDED".equals(fetchRunStatus(http, base, vipRunId)), 10_000L);
            JsonNode vipDetail = MAPPER.readTree(send(http, "GET", base + "/workflow-runs/" + vipRunId, null).body());
            assertThat(nodeStatus(vipDetail, "score")).isEqualTo("SUCCEEDED");
            assertThat(nodeStatus(vipDetail, "route")).isEqualTo("SUCCEEDED");
            assertThat(nodeStatus(vipDetail, "vip")).isEqualTo("SUCCEEDED");
            assertThat(nodeStatus(vipDetail, "standard")).isEqualTo("SKIPPED");
            assertThat(nodeStatus(vipDetail, "fallback")).isEqualTo("SKIPPED");
            assertThat(CelWorkflowTestApp.VIP_CALLS.get()).isEqualTo(1);
            assertThat(CelWorkflowTestApp.STANDARD_CALLS.get()).isZero();
            assertThat(CelWorkflowTestApp.FALLBACK_CALLS.get()).isZero();

            // 触发未命中 CEL 分支、命中同节点第二条 RULE_TREE 分支（standard 执行，vip 与 fallback 剪枝跳过）
            HttpResponse<String> triggerStdResp = send(http, "POST", base + "/workflows/wf-cel-dual-engine/trigger",
                    "{\"input\":{\"region\":\"us-west-2\",\"tier\":\"STANDARD\"}}");
            assertThat(triggerStdResp.statusCode()).isEqualTo(201);
            String stdRunId = MAPPER.readTree(triggerStdResp.body()).path("id").asText();

            awaitEventually(() -> "SUCCEEDED".equals(fetchRunStatus(http, base, stdRunId)), 10_000L);
            JsonNode stdDetail = MAPPER.readTree(send(http, "GET", base + "/workflow-runs/" + stdRunId, null).body());
            assertThat(nodeStatus(stdDetail, "standard")).isEqualTo("SUCCEEDED");
            assertThat(nodeStatus(stdDetail, "vip")).isEqualTo("SKIPPED");
            assertThat(nodeStatus(stdDetail, "fallback")).isEqualTo("SKIPPED");
            assertThat(CelWorkflowTestApp.STANDARD_CALLS.get()).isEqualTo(1);

            // 3. 保存期沙箱安全拦截：非法语法与未注册外部函数均返回 400 WORKFLOW_INVALID_CONDITION
            String badFuncValidateBody = """
                    {
                      "dag": {
                        "nodes": [
                          {
                            "id": "gate",
                            "type": "CONDITION",
                            "branches": [
                              {"name": "evil", "expressionType": "CEL", "expression": "exec('whoami') == 'root'", "targetNodeId": "vip"}
                            ]
                          },
                          {"id": "vip", "type": "TASK", "definitionKey": "cel-vip-settle"}
                        ],
                        "edges": [{"from": "gate", "to": "vip"}]
                      }
                    }
                    """;
            HttpResponse<String> badFuncResp = send(http, "POST", base + "/workflows/validate", badFuncValidateBody);
            assertThat(badFuncResp.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(badFuncResp.body()).path("code").asText())
                    .isEqualTo(JobValidationException.CODE_WORKFLOW_INVALID_CONDITION);

            // 4. 运行期成本上限熔断：向 maxComprehensionIterations=25 的沙箱喂入 60 元素集合，立即失败收敛
            String costWorkflowBody = """
                    {
                      "workflowKey": "wf-cel-cost-guard",
                      "name": "CEL 成本熔断验证",
                      "triggerType": "MANUAL",
                      "dag": {
                        "nodes": [
                          {
                            "id": "gate",
                            "type": "CONDITION",
                            "branches": [
                              {"name": "heavy", "expressionType": "CEL", "expression": "workflow.input.nums.all(n, n >= 0)", "targetNodeId": "vip"}
                            ]
                          },
                          {"id": "vip", "type": "TASK", "definitionKey": "cel-vip-settle"}
                        ],
                        "edges": [{"from": "gate", "to": "vip"}]
                      }
                    }
                    """;
            assertThat(send(http, "POST", base + "/workflows", costWorkflowBody).statusCode()).isEqualTo(201);
            StringBuilder numsJson = new StringBuilder("[");
            for (int i = 0; i < 60; i++) {
                if (i > 0) {
                    numsJson.append(',');
                }
                numsJson.append(i);
            }
            numsJson.append(']');
            HttpResponse<String> costTriggerResp = send(http, "POST", base + "/workflows/wf-cel-cost-guard/trigger",
                    "{\"input\":{\"nums\":" + numsJson + "}}");
            assertThat(costTriggerResp.statusCode()).isEqualTo(201);
            String costRunId = MAPPER.readTree(costTriggerResp.body()).path("id").asText();

            awaitEventually(() -> "FAILED".equals(fetchRunStatus(http, base, costRunId)), 10_000L);
            JsonNode costDetail = MAPPER.readTree(send(http, "GET", base + "/workflow-runs/" + costRunId, null).body());
            assertThat(costDetail.path("run").path("errorCode").asText())
                    .isEqualTo(JobValidationException.CODE_WORKFLOW_INVALID_CONDITION);
            assertThat(costDetail.path("run").path("errorMessage").asText()).contains("上限");
        }
    }

    @Test
    void disabledPluginReportsCapabilityFalseAndFailsFastOnSaveAndScheduleAdvance() throws Exception {
        String dbUrl = "jdbc:h2:mem:cel_disabled_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        SpringApplication app = new SpringApplication(CelWorkflowTestApp.class);
        app.setDefaultProperties(Map.ofEntries(
                Map.entry("server.port", "0"),
                Map.entry("spring.datasource.url", dbUrl),
                Map.entry("spring.datasource.username", "sa"),
                Map.entry("spring.datasource.password", ""),
                Map.entry("ateng.job.console.enabled", "true"),
                Map.entry("ateng.job.scheduler.enabled", "false"),
                Map.entry("ateng.job.worker.enabled", "false"),
                Map.entry("ateng.job.expr.cel.enabled", "false")
        ));

        HttpClient http = HttpClient.newHttpClient();
        try (ConfigurableApplicationContext ctx = app.run()) {
            int port = ctx.getBean(Environment.class).getProperty("local.server.port", Integer.class, 8080);
            String base = "http://127.0.0.1:" + port + "/ateng-job/api/v1";

            // 1. /bootstrap 明确下发 capabilities.celExpression = false
            HttpResponse<String> bootstrapResp = send(http, "GET", base + "/bootstrap", null);
            assertThat(bootstrapResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(bootstrapResp.body())
                    .path("capabilities").path("celExpression").asBoolean()).isFalse();

            // 2. 保存与预校验含 CEL 条件分支的工作流均立即返回 400 EXPRESSION_ENGINE_UNAVAILABLE
            String celDag = """
                    {
                      "nodes": [
                        {
                          "id": "gate",
                          "type": "CONDITION",
                          "branches": [
                            {"name": "cel-only", "expressionType": "CEL", "expression": "workflow.input.flag == true", "targetNodeId": "vip"}
                          ]
                        },
                        {"id": "vip", "type": "TASK", "definitionKey": "cel-vip-settle"}
                      ],
                      "edges": [{"from": "gate", "to": "vip"}]
                    }
                    """;
            HttpResponse<String> validateResp = send(http, "POST", base + "/workflows/validate",
                    "{\"dag\":" + celDag + "}");
            assertThat(validateResp.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(validateResp.body()).path("code").asText())
                    .isEqualTo(JobValidationException.CODE_EXPRESSION_ENGINE_UNAVAILABLE);

            HttpResponse<String> createResp = send(http, "POST", base + "/workflows",
                    "{\"workflowKey\":\"wf-cel-blocked\",\"name\":\"未启用 CEL 插件\",\"triggerType\":\"MANUAL\",\"dag\":" + celDag + "}");
            assertThat(createResp.statusCode()).isEqualTo(400);
            assertThat(MAPPER.readTree(createResp.body()).path("code").asText())
                    .isEqualTo(JobValidationException.CODE_EXPRESSION_ENGINE_UNAVAILABLE);

            // 3. 调度执行期快失败验证：落盘一条已固化含 CEL 条件分支的 WorkflowRun，
            //    在关闭 CEL 插件的节点上推进调度立即失败并返回 EXPRESSION_ENGINE_UNAVAILABLE
            JobEngine engine = ctx.getBean(JobEngine.class);
            long now = engine.clock().millis();
            String runId = UUID.randomUUID().toString();
            WorkflowRun persistedRun = new WorkflowRun(
                    runId,
                    "default",
                    UUID.randomUUID().toString(),
                    "wf-cel-persisted",
                    TriggerSource.MANUAL,
                    null,
                    WorkflowRunStatus.RUNNING,
                    WorkflowFailurePolicy.FAIL_FAST,
                    now,
                    now,
                    null,
                    false,
                    null,
                    "{\"flag\":true}",
                    celDag,
                    null,
                    null,
                    null,
                    null,
                    0L,
                    now,
                    now
            );
            List<WorkflowNodeRun> initialNodes = List.of(
                    new WorkflowNodeRun(
                            UUID.randomUUID().toString(), runId, "default", "gate", WorkflowNodeType.CONDITION,
                            WorkflowNodeRunStatus.PENDING, null, null, null, null, null, null, null,
                            null, null, 0L, now, now
                    ),
                    new WorkflowNodeRun(
                            UUID.randomUUID().toString(), runId, "default", "vip", WorkflowNodeType.TASK,
                            WorkflowNodeRunStatus.PENDING, "cel-vip-settle", null, null, null, null, null, null,
                            null, null, 0L, now, now
                    )
            );
            engine.workflowRunStore().createRun(persistedRun, initialNodes, BizKeyConflictPolicy.IGNORE_EXISTING, now);

            engine.advanceWorkflowRun(runId);

            WorkflowRunDetail detail = engine.workflowRunStore().findDetailById(runId).orElseThrow();
            assertThat(detail.run().status()).isEqualTo(WorkflowRunStatus.FAILED);
            assertThat(detail.run().errorCode()).isEqualTo(JobValidationException.CODE_EXPRESSION_ENGINE_UNAVAILABLE);
            WorkflowNodeRun gateNode = detail.nodes().stream()
                    .filter(n -> "gate".equals(n.nodeId()))
                    .findFirst()
                    .orElseThrow();
            assertThat(gateNode.status()).isEqualTo(WorkflowNodeRunStatus.FAILED);
            assertThat(gateNode.errorCode()).isEqualTo(JobValidationException.CODE_EXPRESSION_ENGINE_UNAVAILABLE);
        }
    }

    private static String fetchRunStatus(HttpClient http, String base, String runId) {
        try {
            HttpResponse<String> r = send(http, "GET", base + "/workflow-runs/" + runId, null);
            if (r.statusCode() != 200) {
                return "";
            }
            return MAPPER.readTree(r.body()).path("run").path("status").asText();
        } catch (Exception ex) {
            return "";
        }
    }

    private static String nodeStatus(JsonNode detail, String nodeId) {
        for (JsonNode node : detail.path("nodes")) {
            if (nodeId.equals(node.path("nodeId").asText())) {
                return node.path("status").asText();
            }
        }
        return "";
    }

    private static HttpResponse<String> send(HttpClient http,
                                             String method,
                                             String url,
                                             String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitEventually(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(30);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
