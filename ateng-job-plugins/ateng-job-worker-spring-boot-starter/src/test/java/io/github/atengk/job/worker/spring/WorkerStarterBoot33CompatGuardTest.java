package io.github.atengk.job.worker.spring;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerLogbackMdcAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerAutoConfiguration;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerMicrometerTracingAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperties;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 零 DB Worker Starter Spring Boot 3.0 ~ 3.3.x 兼容守卫测试（#170 / ADR-0002）。
 *
 * <p>通过 {@link FilteredClassLoader} 屏蔽 Spring Boot 3.4+ 新增的 {@link ConditionalOnProperties}，
 * 在 3.5.x 单测中真实复现 Spring Boot 3.3.x 宿主运行期环境，验证纯客户端模式零启动崩溃、
 * 默认关闭态绝不越权装配 {@link HttpJobHandler}，并静态扫描编译产物字节码零 3.4+ 专属条件注解。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
class WorkerStarterBoot33CompatGuardTest {

    private static final List<byte[]> FORBIDDEN_DESCRIPTORS = List.of(
            "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnProperties;".getBytes(StandardCharsets.UTF_8),
            "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnBooleanProperty;".getBytes(StandardCharsets.UTF_8)
    );

    private final ApplicationContextRunner boot33SimulatedRunner = new ApplicationContextRunner()
            .withClassLoader(new FilteredClassLoader(ConditionalOnProperties.class))
            .withConfiguration(AutoConfigurations.of(
                    JacksonAutoConfiguration.class,
                    AtengJobWorkerMicrometerAutoConfiguration.class,
                    AtengJobWorkerMicrometerTracingAutoConfiguration.class,
                    AtengJobWorkerLogbackMdcAutoConfiguration.class,
                    AtengJobWorkerAutoConfiguration.class
            ));

    @Test
    void workerStarterBytecodeMustNotContainBoot34ExclusiveConditionAnnotations() throws IOException {
        Path classesRoot = Path.of("target/classes").toAbsolutePath();
        assertThat(classesRoot).isDirectory();
        List<String> violations = new ArrayList<>();
        int scanned = 0;
        try (Stream<Path> files = Files.walk(classesRoot)) {
            for (Path classFile : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                scanned++;
                byte[] bytes = Files.readAllBytes(classFile);
                for (byte[] forbidden : FORBIDDEN_DESCRIPTORS) {
                    if (containsBytes(bytes, forbidden)) {
                        violations.add(classesRoot.relativize(classFile) + " -> "
                                + new String(forbidden, StandardCharsets.UTF_8));
                    }
                }
            }
        }
        assertThat(scanned).isGreaterThan(0);
        assertThat(violations)
                .as("ateng-job-worker-spring-boot-starter 编译产物禁止包含 ConditionalOnProperties / ConditionalOnBooleanProperty")
                .isEmpty();
    }

    @Test
    void remoteClientOnlyModeStartsCleanlyWithoutBoot34ConditionalOnProperties() {
        boot33SimulatedRunner
                .withPropertyValues(
                        "ateng.job.worker.enabled=false",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(JobEngine.class);
                    assertThat(context).doesNotHaveBean(SsrfGuard.class);
                    assertThat(context).doesNotHaveBean(HttpJobHandler.class);
                    assertThat(context).hasSingleBean(JobClient.class);
                });
    }

    @Test
    void defaultWorkerModeDoesNotActivateHttpJobWithoutBoot34ConditionalOnProperties() {
        boot33SimulatedRunner
                .withPropertyValues(
                        "ateng.job.worker.enabled=true",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(JobEngine.class);
                    assertThat(context).hasSingleBean(SsrfGuard.class);
                    assertThat(context).doesNotHaveBean(HttpJobHandler.class);
                });
    }

    @Test
    void enablesHttpJobOnlyWhenBothWorkerAndHttpJobAreEnabled() {
        boot33SimulatedRunner
                .withPropertyValues(
                        "ateng.job.worker.enabled=true",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(HttpJobHandler.class);
                });

        boot33SimulatedRunner
                .withPropertyValues(
                        "ateng.job.worker.enabled=false",
                        "ateng.job.http-job.enabled=true",
                        "ateng.job.remote.server-urls=http://127.0.0.1:18080"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(SsrfGuard.class);
                    assertThat(context).doesNotHaveBean(HttpJobHandler.class);
                });
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || haystack.length < needle.length) {
            return false;
        }
        int limit = haystack.length - needle.length;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
