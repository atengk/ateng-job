package io.github.atengk.job.engine;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构门禁守卫测试：守护 M2 分层依赖红线（含 Enforcer 5 段 scope 语法防误写）、
 * {@code ateng-job-plugins} 聚合父模块、{@code ateng-job-bom} 插件坐标托管以及
 * {@code ateng-job-server} 相对路径 {@code loader.path} 契约不被回退。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class LayeredGovernanceGuardTest {

    // Enforcer bannedDependencies 的 scope 必须精确位于第 5 段（groupId:artifactId:version:type:scope，恰好 4 个冒号）
    private static final Pattern SCOPE_EXCLUDE_PATTERN =
            Pattern.compile("<exclude>([^<]+:(?:compile|runtime|provided))</exclude>");

    @Test
    void rootPomAndPluginsParentMaintainLayeredEnforcerAndBomCoordinates() throws IOException {
        Path repoRoot = resolveRepoRoot();
        String rootPom = Files.readString(repoRoot.resolve("pom.xml"), StandardCharsets.UTF_8);
        String bomPom = Files.readString(repoRoot.resolve("ateng-job-bom/pom.xml"), StandardCharsets.UTF_8);
        String pluginsPom = Files.readString(repoRoot.resolve("ateng-job-plugins/pom.xml"), StandardCharsets.UTF_8);

        assertThat(rootPom)
                .contains("<module>ateng-job-plugins</module>")
                .contains("<ateng.job.enforcer.allow-netty>false</ateng.job.enforcer.allow-netty>")
                .contains("<ateng.job.enforcer.allow-cel-deps>false</ateng.job.enforcer.allow-cel-deps>")
                .contains("<ateng.job.enforcer.allow-plugins>false</ateng.job.enforcer.allow-plugins>")
                .contains("<ateng.job.enforcer.allow-remote-transport>false</ateng.job.enforcer.allow-remote-transport>")
                .contains("<id>enforce-no-netty</id>")
                .contains("<id>enforce-no-cel-deps</id>")
                .contains("<exclude>dev.cel:*</exclude>")
                .contains("<exclude>com.google.guava:*</exclude>")
                .contains("<exclude>com.google.protobuf:*</exclude>")
                .contains("<exclude>org.antlr:*</exclude>")
                .contains("<id>enforce-no-plugin-leak</id>")
                .contains("<id>enforce-no-remote-transport-leak</id>")
                .contains("<exclude>io.github.atengk:ateng-job-plugin-*:*:*:compile</exclude>")
                .contains("<exclude>io.github.atengk:ateng-job-transport-*:*:*:compile</exclude>")
                .contains("<exclude>io.github.atengk:ateng-job-worker-spring-boot-starter:*:*:compile</exclude>");

        assertThat(pluginsPom)
                .contains("<artifactId>ateng-job-plugins</artifactId>")
                .contains("<module>ateng-job-transport-http</module>")
                .contains("<module>ateng-job-worker-spring-boot-starter</module>")
                .contains("<module>ateng-job-plugin-event-webhook</module>")
                .contains("<module>ateng-job-plugin-event-kafka</module>")
                .contains("<module>ateng-job-plugin-event-rabbitmq</module>")
                .contains("<module>ateng-job-plugin-event-rocketmq</module>")
                .contains("<module>ateng-job-plugin-log-es</module>")
                .contains("<module>ateng-job-plugin-log-clickhouse</module>")
                .contains("<module>ateng-job-plugin-expr-cel</module>")
                .contains("<id>enforce-plugin-isolation</id>")
                .contains("<exclude>io.github.atengk:ateng-job-spring-boot-starter:*:*:compile</exclude>")
                .contains("<exclude>io.github.atengk:ateng-job-server:*:*:compile</exclude>");

        for (String pomRelative : List.of(
                "pom.xml",
                "ateng-job-plugins/pom.xml",
                "ateng-job-plugins/ateng-job-transport-http/pom.xml",
                "ateng-job-plugins/ateng-job-worker-spring-boot-starter/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-webhook/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-kafka/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-rabbitmq/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-rocketmq/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-es/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-clickhouse/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-expr-cel/pom.xml",
                "ateng-job-core/pom.xml",
                "ateng-job-storage-jdbc/pom.xml",
                "ateng-job-engine/pom.xml",
                "ateng-job-admin-api/pom.xml",
                "ateng-job-spring-boot-starter/pom.xml")) {
            String content = Files.readString(repoRoot.resolve(pomRelative), StandardCharsets.UTF_8);
            var matcher = SCOPE_EXCLUDE_PATTERN.matcher(content);
            int matchedCount = 0;
            while (matcher.find()) {
                matchedCount++;
                String rule = matcher.group(1);
                assertThat(rule.split(":", -1))
                        .as("%s 中的作用域拦截规则 %s 必须为精确 5 段（groupId:artifactId:version:type:scope）",
                                pomRelative, rule)
                        .hasSize(5);
            }
            assertThat(matchedCount)
                    .as("%s 必须包含有效的 scope 级 Enforcer 规则", pomRelative)
                    .isGreaterThan(0);
        }

        for (String artifactId : new String[]{
                "ateng-job-transport-http",
                "ateng-job-worker-spring-boot-starter",
                "ateng-job-plugin-wakeup-redis",
                "ateng-job-plugin-log-loki",
                "ateng-job-plugin-log-s3",
                "ateng-job-plugin-event-webhook",
                "ateng-job-plugin-event-kafka",
                "ateng-job-plugin-event-rabbitmq",
                "ateng-job-plugin-event-rocketmq",
                "ateng-job-plugin-log-es",
                "ateng-job-plugin-log-clickhouse",
                "ateng-job-plugin-expr-cel"
        }) {
            assertThat(bomPom).contains("<artifactId>" + artifactId + "</artifactId>");
            assertThat(rootPom).contains("<artifactId>" + artifactId + "</artifactId>");
        }

        // 校验核心、适配器、业务 Starter 及所有 M2 插件绝未开启 allow-cel-deps 放行开关
        for (String protectedCelPom : List.of(
                "ateng-job-core/pom.xml",
                "ateng-job-storage-jdbc/pom.xml",
                "ateng-job-engine/pom.xml",
                "ateng-job-admin-api/pom.xml",
                "ateng-job-spring-boot-starter/pom.xml",
                "ateng-job-plugins/ateng-job-transport-http/pom.xml",
                "ateng-job-plugins/ateng-job-worker-spring-boot-starter/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-wakeup-redis/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-loki/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-s3/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-es/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-clickhouse/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-webhook/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-kafka/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-rabbitmq/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-event-rocketmq/pom.xml")) {
            String content = Files.readString(repoRoot.resolve(protectedCelPom), StandardCharsets.UTF_8);
            assertThat(content)
                    .as("%s 严禁放行 CEL 传递依赖门禁", protectedCelPom)
                    .doesNotContain("<ateng.job.enforcer.allow-cel-deps>true</ateng.job.enforcer.allow-cel-deps>");
        }

        // 校验核心、适配器与业务 Starter 绝未开启 allow-netty 放行开关
        for (String protectedNettyPom : List.of(
                "ateng-job-core/pom.xml",
                "ateng-job-storage-jdbc/pom.xml",
                "ateng-job-engine/pom.xml",
                "ateng-job-admin-api/pom.xml",
                "ateng-job-spring-boot-starter/pom.xml",
                "ateng-job-plugins/ateng-job-transport-http/pom.xml",
                "ateng-job-plugins/ateng-job-worker-spring-boot-starter/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-es/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-log-clickhouse/pom.xml",
                "ateng-job-plugins/ateng-job-plugin-expr-cel/pom.xml")) {
            String content = Files.readString(repoRoot.resolve(protectedNettyPom), StandardCharsets.UTF_8);
            assertThat(content)
                    .as("%s 严禁放行 Netty 门禁", protectedNettyPom)
                    .doesNotContain("<ateng.job.enforcer.allow-netty>true</ateng.job.enforcer.allow-netty>");
        }
    }

    @Test
    void serverDeploymentTemplatesUseRelativeLoaderPath() throws IOException {
        Path repoRoot = resolveRepoRoot();
        String dockerfile = Files.readString(repoRoot.resolve("deploy/docker/Dockerfile"), StandardCharsets.UTF_8);
        String compose = Files.readString(repoRoot.resolve("deploy/docker/docker-compose.yml"), StandardCharsets.UTF_8);
        String clusterCompose = Files.readString(
                repoRoot.resolve("deploy/docker/docker-compose.cluster.yml"), StandardCharsets.UTF_8);
        String helmValues = Files.readString(
                repoRoot.resolve("deploy/helm/ateng-job-server/values.yaml"), StandardCharsets.UTF_8);
        String helmConfigMap = Files.readString(
                repoRoot.resolve("deploy/helm/ateng-job-server/templates/configmap.yaml"), StandardCharsets.UTF_8);
        String k8sConfigMap = Files.readString(repoRoot.resolve("deploy/k8s/configmap.yaml"), StandardCharsets.UTF_8);

        assertThat(dockerfile)
                .contains("/app/drivers /app/plugins")
                .contains("LOADER_PATH=./drivers,./plugins")
                .doesNotContain("LOADER_PATH=/app/drivers");
        assertThat(compose).contains("LOADER_PATH: ${LOADER_PATH:-./drivers,./plugins}");
        assertThat(clusterCompose).contains("LOADER_PATH: ${LOADER_PATH:-./drivers,./plugins}");
        assertThat(helmValues).contains("loaderPath: \"./drivers,./plugins\"");
        assertThat(helmConfigMap).contains("LOADER_PATH: {{ .Values.config.loaderPath | quote }}");
        assertThat(k8sConfigMap).contains("LOADER_PATH: \"./drivers,./plugins\"");
    }

    private static Path resolveRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pom.xml"))
                    && Files.isDirectory(current.resolve("ateng-job-plugins"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("未定位到仓库根目录");
    }
}
