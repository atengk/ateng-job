package io.github.atengk.job.server;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperties;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Boot 3.0 ~ 3.5.x 自动装配字节码兼容守卫测试（#170 / ADR-0002）。
 *
 * <p>Spring Boot 3.4.0 才为 {@code @ConditionalOnProperty} 引入 {@code @Repeatable(ConditionalOnProperties.class)}，
 * 在 3.5.x 基线编译时若对同一类或方法叠写多个 {@code @ConditionalOnProperty}，{@code javac} 会合成
 * {@code @ConditionalOnProperties} 容器注解，导致 Spring Boot 3.0 ~ 3.3.x 宿主静默丢弃全部属性条件。
 * 本测试扫描全部 Starter、插件与服务端的编译产物字节码，确保永不回归引入 3.4+ 专属条件注解。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
class SpringBoot33CompatBytecodeGuardTest {

    private static final String PACKAGE_PREFIX = "io/github/atengk/job/";

    /**
     * 严禁出现在任意生产 {@code .class} 字节码常量池中的 Spring Boot 3.4+ 专属条件注解描述符。
     */
    private static final List<byte[]> FORBIDDEN_DESCRIPTORS = List.of(
            "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnProperties;".getBytes(StandardCharsets.UTF_8),
            "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnBooleanProperty;".getBytes(StandardCharsets.UTF_8)
    );

    /**
     * 历史上存在组合属性条件的 13 个关键自动装配类，显式断言全部纳入扫描防空跑假绿。
     */
    private static final List<String> REQUIRED_AUTO_CONFIG_CLASSES = List.of(
            "io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration",
            "io.github.atengk.job.spring.autoconfigure.AtengJobAdminWebAutoConfiguration",
            "io.github.atengk.job.spring.autoconfigure.AtengJobSecurityBridgeAutoConfiguration",
            "io.github.atengk.job.plugin.wakeup.redis.spring.AtengJobRedisWakeupAutoConfiguration",
            "io.github.atengk.job.plugin.log.loki.spring.AtengJobLokiLogAutoConfiguration",
            "io.github.atengk.job.plugin.log.s3.spring.AtengJobS3LogAutoConfiguration",
            "io.github.atengk.job.plugin.log.es.spring.AtengJobEsLogAutoConfiguration",
            "io.github.atengk.job.plugin.log.clickhouse.spring.AtengJobClickHouseLogAutoConfiguration",
            "io.github.atengk.job.plugin.event.webhook.spring.AtengJobWebhookEventAutoConfiguration",
            "io.github.atengk.job.plugin.event.kafka.spring.AtengJobKafkaEventAutoConfiguration",
            "io.github.atengk.job.plugin.event.rabbitmq.spring.AtengJobRabbitMqEventAutoConfiguration",
            "io.github.atengk.job.plugin.event.rocketmq.spring.AtengJobRocketMqEventAutoConfiguration",
            "io.github.atengk.job.plugin.expr.cel.spring.AtengJobCelExpressionAutoConfiguration"
    );

    @Test
    void allStarterAndPluginBytecodeMustNotContainBoot34ExclusiveConditionAnnotations() throws IOException {
        String classpath = System.getProperty("java.class.path", "");
        String[] entries = classpath.split(java.io.File.pathSeparator);

        Set<String> scannedClasses = new LinkedHashSet<>();
        List<String> violations = new ArrayList<>();

        for (String entry : entries) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            Path path = Path.of(entry);
            if (!Files.exists(path)) {
                continue;
            }
            // 仅扫描生产类目录与本仓库模块 JAR，跳过 test-classes 避免误扫测试类自身常量
            String normalized = path.toAbsolutePath().toString().replace('\\', '/');
            if (normalized.endsWith("/test-classes") || normalized.endsWith("-tests.jar")) {
                continue;
            }
            if (Files.isDirectory(path)) {
                scanDirectory(path, scannedClasses, violations);
            } else if (normalized.endsWith(".jar") && normalized.contains("ateng-job")) {
                scanJar(path, scannedClasses, violations);
            }
        }

        assertThat(scannedClasses)
                .as("必须扫描到全部 13 个关键自动装配类，防止扫描路径失效造成假绿")
                .containsAll(REQUIRED_AUTO_CONFIG_CLASSES);

        assertThat(violations)
                .as("全部 Starter 与插件生产字节码禁止生成 Spring Boot 3.4+ 专属 ConditionalOnProperties / ConditionalOnBooleanProperty")
                .isEmpty();
    }

    @Test
    void keyAutoConfigurationsMustNotDeclareConditionalOnPropertiesAtRuntime() throws ClassNotFoundException {
        List<String> violations = new ArrayList<>();
        for (String className : REQUIRED_AUTO_CONFIG_CLASSES) {
            Class<?> clazz = Class.forName(className);
            if (clazz.isAnnotationPresent(ConditionalOnProperties.class)) {
                violations.add(className + " [class]");
            }
            for (Method method : clazz.getDeclaredMethods()) {
                if (method.isAnnotationPresent(ConditionalOnProperties.class)) {
                    violations.add(className + "#" + method.getName() + " [method]");
                }
            }
        }
        assertThat(violations)
                .as("关键自动装配类及其 @Bean 方法严禁携带合成的 @ConditionalOnProperties 注解")
                .isEmpty();
    }

    private static void scanDirectory(Path root, Set<String> scannedClasses, List<String> violations) throws IOException {
        Path packageDir = root.resolve(PACKAGE_PREFIX);
        if (!Files.isDirectory(packageDir)) {
            return;
        }
        try (Stream<Path> files = Files.walk(packageDir)) {
            for (Path classFile : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                String relative = root.relativize(classFile).toString().replace('\\', '/');
                String className = toClassName(relative);
                scannedClasses.add(className);
                inspectBytes(className, Files.readAllBytes(classFile), violations);
            }
        }
    }

    private static void scanJar(Path jarPath, Set<String> scannedClasses, List<String> violations) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.startsWith(PACKAGE_PREFIX) && name.endsWith(".class")) {
                    String className = toClassName(name);
                    scannedClasses.add(className);
                    try (InputStream in = jar.getInputStream(entry)) {
                        inspectBytes(className, in.readAllBytes(), violations);
                    }
                }
            }
        }
    }

    private static void inspectBytes(String className, byte[] bytecode, List<String> violations) {
        for (byte[] forbidden : FORBIDDEN_DESCRIPTORS) {
            if (containsBytes(bytecode, forbidden)) {
                violations.add(className + " -> " + new String(forbidden, StandardCharsets.UTF_8));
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

    private static String toClassName(String entryPath) {
        return entryPath.substring(0, entryPath.length() - ".class".length()).replace('/', '.');
    }
}
