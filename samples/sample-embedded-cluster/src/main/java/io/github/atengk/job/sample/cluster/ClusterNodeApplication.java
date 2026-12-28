package io.github.atengk.job.sample.cluster;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 3 副本同库嵌入式集群示例节点启动入口。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@SpringBootApplication
public class ClusterNodeApplication {

    public static void main(String[] args) {
        SpringApplication.run(ClusterNodeApplication.class, args);
    }
}
