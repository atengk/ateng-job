package io.github.atengk.job.spring;

import io.github.atengk.job.spring.autoconfigure.AtengJobAdminWebAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobSecurityBridgeAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperties;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 嵌入式 Starter Spring Boot 3.0 ~ 3.5.x 自动装配字节码兼容守卫测试（#170 / ADR-0002）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class SpringBoot33CompatGuardTest {

    private static final List<byte[]> FORBIDDEN_DESCRIPTORS = List.of(
            "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnProperties;".getBytes(StandardCharsets.UTF_8),
            "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnBooleanProperty;".getBytes(StandardCharsets.UTF_8)
    );

    @Test
    void starterBytecodeMustNotContainBoot34ExclusiveConditionAnnotations() throws IOException {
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
                .as("ateng-job-spring-boot-starter 编译产物禁止包含 ConditionalOnProperties / ConditionalOnBooleanProperty")
                .isEmpty();
    }

    @Test
    void adminWebAndSecurityBridgeAutoConfigurationsHaveNoSynthesizedConditionalOnProperties() {
        for (Class<?> clazz : List.of(AtengJobAdminWebAutoConfiguration.class, AtengJobSecurityBridgeAutoConfiguration.class)) {
            assertThat(clazz.isAnnotationPresent(ConditionalOnProperties.class)).isFalse();
            for (Method method : clazz.getDeclaredMethods()) {
                assertThat(method.isAnnotationPresent(ConditionalOnProperties.class)).isFalse();
            }
        }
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
