package io.github.atengk.job.spring;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.core.store.WorkflowRunStore;
import io.github.atengk.job.engine.JobEngineConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证 Spring Boot 嵌入式自动装配正确注册 {@link WorkflowClient}、{@link WorkflowDefinitionStore}、
 * {@link WorkflowRevisionStore} 与 {@code ateng.job.workflow.max-nodes} 配置，并与 Jackson 编解码协同工作。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class AtengJobWorkflowAutoConfigurationTest {

    @SpringBootApplication
    static class WorkflowStarterTestApp {
    }

    @Test
    void autoConfiguresWorkflowClientStoresMaxNodesAndCrossAggregateProtection() {
        String dbUrl = "jdbc:h2:mem:wf_starter_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        SpringApplication app = new SpringApplication(WorkflowStarterTestApp.class);
        app.setWebApplicationType(WebApplicationType.NONE);

        try (ConfigurableApplicationContext ctx = app.run(
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.console.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.retention.workflow-run-retention=14d",
                "--ateng.job.retention.workflow-revision-max-count=50",
                "--ateng.job.workflow.max-nodes=3"
        )) {
            JobEngineConfig engineConfig = ctx.getBean(JobEngineConfig.class);
            assertThat(engineConfig.workflowRunRetention()).isEqualTo(Duration.ofDays(14));
            assertThat(engineConfig.workflowRevisionRetentionCount()).isEqualTo(50);
            assertThat(ctx.getBean(WorkflowDefinitionStore.class)).isNotNull();
            assertThat(ctx.getBean(WorkflowRevisionStore.class)).isNotNull();
            assertThat(ctx.getBean(WorkflowRunStore.class)).isNotNull();
            JobClient jobClient = ctx.getBean(JobClient.class);
            WorkflowClient workflowClient = ctx.getBean(WorkflowClient.class);

            jobClient.createDefinition(CreateJobDefinitionRequest.builder("step-a", "step-a").manual().build());
            jobClient.createDefinition(CreateJobDefinitionRequest.builder("step-b", "step-b").manual().build());

            // 1. 验证 ateng.job.workflow.max-nodes=3 生效（4 节点立即拒绝）
            WorkflowDag overLimit = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("n1", "step-a"))
                    .addNode(WorkflowDagNode.task("n2", "step-a"))
                    .addNode(WorkflowDagNode.task("n3", "step-a"))
                    .addNode(WorkflowDagNode.task("n4", "step-a"))
                    .build();
            assertThatThrownBy(() -> workflowClient.createWorkflow(
                    CreateWorkflowDefinitionRequest.builder("too-big").dag(overLimit).build()))
                    .isInstanceOf(JobValidationException.class)
                    .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                            .isEqualTo(JobValidationException.CODE_WORKFLOW_NODE_LIMIT_EXCEEDED));

            // 2. 创建、更新、回滚与跨聚合删除保护闭环
            WorkflowDag dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("n1", "step-a"))
                    .addNode(WorkflowDagNode.task("n2", "step-b"))
                    .addEdge("n1", "n2")
                    .build();
            WorkflowDefinition created = workflowClient.createWorkflow(
                    CreateWorkflowDefinitionRequest.builder("spring-wf")
                            .displayName("Spring 集成工作流")
                            .dag(dag)
                            .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                            .build());
            WorkflowDefinition updated = workflowClient.updateWorkflow(
                    UpdateWorkflowDefinitionRequest.builder("spring-wf", created.version())
                            .failurePolicy(WorkflowFailurePolicy.WAIT_ACTIVE)
                            .build());
            assertThat(workflowClient.rollbackWorkflow(
                    RollbackWorkflowDefinitionRequest.builder("spring-wf", 1L)
                            .expectedVersion(updated.version())
                            .build()).workflow().failurePolicy())
                    .isEqualTo(WorkflowFailurePolicy.FAIL_FAST);

            assertThatThrownBy(() -> jobClient.deleteDefinition("step-a"))
                    .isInstanceOf(JobConflictException.class)
                    .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                            .isEqualTo(JobConflictException.CODE_DEFINITION_IN_USE_BY_WORKFLOW));

            // 3. 验证 WorkflowRunStore 自动装配与 triggerWorkflow 固化快照及详情查询
            String runId = workflowClient.triggerWorkflow(TriggerWorkflowRequest.builder("spring-wf")
                    .input(java.util.Map.of("env", "test"))
                    .bizKey("spring-biz-1")
                    .build());
            WorkflowRunDetail detail = workflowClient.findWorkflowRunDetail(runId).orElseThrow();
            assertThat(detail.run().status()).isEqualTo(WorkflowRunStatus.RUNNING);
            assertThat(detail.nodes()).hasSize(2);
        }
    }
}
