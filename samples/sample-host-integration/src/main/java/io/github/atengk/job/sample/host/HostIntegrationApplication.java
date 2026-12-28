package io.github.atengk.job.sample.host;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 三方宿主集成标杆示例入口：同时演示 Spring Security 零代码软桥接、Sa-Token 自定义 SPI、
 * {@code TenantScope} 多租户隔离、{@code allowedWorkerGroups} 数据域与免登 {@code iframe} 门户。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@SpringBootApplication
public class HostIntegrationApplication {

    public static void main(String[] args) {
        SpringApplication.run(HostIntegrationApplication.class, args);
    }
}
