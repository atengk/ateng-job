package io.github.atengk.job.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * {@code ateng-job-server} 独立多副本服务端启动入口。
 *
 * <p>M1 阶段作为共享库 Active-Active 调度与控制台壳运行（零自建账号表），
 * 并保持镜像名、Helm Chart 与环境变量面向 M2 跨库中心的零破坏平滑升维。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
@SpringBootApplication
public class AtengJobServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(AtengJobServerApplication.class, args);
    }
}
