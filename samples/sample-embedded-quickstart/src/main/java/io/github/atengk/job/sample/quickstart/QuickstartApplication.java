package io.github.atengk.job.sample.quickstart;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 30 秒零外部依赖 H2 嵌入式快速体验示例入口。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@SpringBootApplication
public class QuickstartApplication {

    public static void main(String[] args) {
        SpringApplication.run(QuickstartApplication.class, args);
    }
}
