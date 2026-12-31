package io.github.atengk.job.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * {@code ateng-job-server} 独立多副本服务端启动入口。
 *
 * <p>作为独立多副本云原生调度与控制台发行壳，默认零外置中间件即可启动，并原位内置 M2/M3 全量官方插件
 * （跨库长轮询传输、Redis 唤醒、Loki / S3 / Elasticsearch / ClickHouse 日志、4 类旁路事件与 {@code cel-java}
 * 沙箱表达式引擎），全部默认关闭，通过标准 {@code ATENG_JOB_*} 环境变量按需激活。</p>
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
