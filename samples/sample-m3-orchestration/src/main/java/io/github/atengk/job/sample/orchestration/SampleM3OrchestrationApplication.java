package io.github.atengk.job.sample.orchestration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * M3 高阶编排与计算综合示例的零数据库远程微服务执行节点启动入口。
 *
 * <p>本服务严格零 {@code DataSource}、零 {@code spring-jdbc}、零 Netty、零 CEL 依赖，仅通过
 * {@code ateng-job-worker-spring-boot-starter} 出站 HTTP 长轮询对接 {@code ateng-job-server}，
 * 并通过 {@code etl} / {@code risk} / {@code settlement} 三个 Spring Profile 分别扮演不同
 * {@code WorkerGroup} 微服务，完整演示 {@code DynamicSharding} 动态切片（含失败分片续跑）、
 * 跨工作组菱形条件 {@code WorkflowDag}（{@code RULE_TREE} + {@code CEL} + 不可变断点续跑）与全局日志检索。</p>
 *
 * @author Ateng
 * @since 2026-12-31
 */
@SpringBootApplication
public class SampleM3OrchestrationApplication {

    public static void main(String[] args) {
        SpringApplication.run(SampleM3OrchestrationApplication.class, args);
    }
}
