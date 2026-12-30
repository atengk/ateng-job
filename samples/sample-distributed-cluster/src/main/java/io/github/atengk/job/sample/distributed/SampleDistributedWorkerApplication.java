package io.github.atengk.job.sample.distributed;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 跨库云原生分布式集群零数据库微服务执行节点启动入口。
 *
 * <p>本服务零 {@code DataSource}、零 {@code spring-jdbc}、零 Netty 依赖，仅凭单向出站 HTTP 长轮询
 * 对接 2 副本 {@code ateng-job-server}（经由 Nginx L7 或多中心地址列表），通过 {@code orders} /
 * {@code billing} Profile 分别扮演不同 {@code WorkerGroup} 业务微服务节点。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
@SpringBootApplication
public class SampleDistributedWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(SampleDistributedWorkerApplication.class, args);
    }
}
