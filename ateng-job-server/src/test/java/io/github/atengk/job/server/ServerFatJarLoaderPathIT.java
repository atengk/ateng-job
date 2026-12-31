package io.github.atengk.job.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code ateng-job-server} 可执行 Fat Jar 与相对路径 {@code -Dloader.path=./drivers,./plugins}
 * 外置扩展 JAR 加载端到端集成测试（在 {@code package} 之后由 {@code failsafe} 执行）。
 *
 * <p>测试动态编译打包一个外部自定义 {@code SqlDialectProvider} SPI JAR 放入临时工作目录的
 * {@code ./plugins/}，以真实子进程方式执行 {@code java -Dloader.path=./drivers,./plugins -jar ateng-job-server-*.jar}
 * 并指定 {@code ATENG_JOB_STORAGE_DIALECT=ext-loader-demo}，证明 PropertiesLauncher 相对路径外挂机制
 * 完整可用、SHA-256 校验文件存在且健康探针与控制台均正常就绪。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class ServerFatJarLoaderPathIT {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Test
    void loadsExternalSpiJarViaRelativeLoaderPathAndStartsReadinessHealthy(@TempDir Path workDir) throws Exception {
        Path targetDir = Path.of("target").toAbsolutePath();
        Path fatJar = findFatJar(targetDir);
        Path checksumsFile = targetDir.resolve("checksums.txt");
        assertThat(fatJar).isRegularFile();
        assertThat(checksumsFile).isRegularFile();
        assertThat(Files.readString(checksumsFile, StandardCharsets.UTF_8))
                .contains(fatJar.getFileName().toString());

        // 1. 准备物理机与容器一致的相对路径目录 ./drivers 与 ./plugins，并动态编译打包外置 SPI JAR
        Path driversDir = Files.createDirectories(workDir.resolve("drivers"));
        Path pluginsDir = Files.createDirectories(workDir.resolve("plugins"));
        assertThat(driversDir).isDirectory();
        Path externalSpiJar = buildExternalDialectSpiJar(workDir, pluginsDir.resolve("ext-loader-demo-dialect.jar"));
        assertThat(externalSpiJar).isRegularFile();

        int freePort = findFreePort();
        Path logFile = workDir.resolve("server-loader-path.log");
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();

        // 2. 以相对路径 -Dloader.path=./drivers,./plugins 启动真实可执行 Fat Jar 并强制启用外置方言名
        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-Xms128m",
                "-Xmx512m",
                "-Dfile.encoding=UTF-8",
                "-Dloader.path=./drivers,./plugins",
                "-jar",
                fatJar.toString()
        );
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        pb.environment().put("SERVER_PORT", String.valueOf(freePort));
        pb.environment().put("ATENG_JOB_STORAGE_DIALECT", "ext-loader-demo");
        pb.environment().put("ATENG_JOB_SERVER_AUTH_MODE", "NONE");
        pb.environment().put("ATENG_JOB_RETENTION_ENABLED", "false");
        pb.environment().put("MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS", "always");

        Process process = pb.start();
        try {
            boolean ready = waitForReadiness(freePort, Duration.ofSeconds(45), process);
            String serverLogs = Files.exists(logFile) ? Files.readString(logFile, StandardCharsets.UTF_8) : "";
            assertThat(ready)
                    .as("ateng-job-server Fat Jar 应经由 -Dloader.path=./drivers,./plugins 加载 ext-loader-demo 方言并就绪，日志：\n%s",
                            serverLogs)
                    .isTrue();

            HttpResponse<String> liveness = sendGet(freePort, "/actuator/health/liveness");
            assertThat(liveness.statusCode()).isEqualTo(200);
            assertThat(liveness.body()).contains("\"status\":\"UP\"");

            HttpResponse<String> readiness = sendGet(freePort, "/actuator/health/readiness");
            assertThat(readiness.statusCode()).isEqualTo(200);
            assertThat(readiness.body())
                    .contains("\"status\":\"UP\"")
                    .contains("\"logStore\":\"jdbc\"")
                    .contains("\"logSearch\":false")
                    .contains("\"celExpression\":false");

            HttpResponse<String> prometheus = sendGet(freePort, "/actuator/prometheus");
            assertThat(prometheus.statusCode()).isEqualTo(200);
            assertThat(prometheus.body()).contains("ateng_job_");

            // 确认迁移日志使用了外置 SPI 提供的 ext-loader-demo 方言（若未加载到外置 JAR 启动阶段即已快速失败）
            assertThat(serverLogs).contains("ext-loader-demo");

            HttpResponse<String> bootstrap = sendGet(freePort, "/ateng-job/api/v1/bootstrap");
            assertThat(bootstrap.statusCode()).isEqualTo(200);
            assertThat(bootstrap.body())
                    .contains("\"authMode\":\"server-none\"")
                    .contains("\"celExpression\":false")
                    .contains("\"logSearch\":false");

            // 确认 M3 工作流与执行/分片控制面端点已就绪，且默认 JDBC 下全局日志检索准确返回 501
            HttpResponse<String> workflows = sendGet(freePort, "/ateng-job/api/v1/workflows");
            assertThat(workflows.statusCode()).isEqualTo(200);
            assertThat(workflows.body()).contains("\"items\":[]");

            HttpResponse<String> executions = sendGet(freePort, "/ateng-job/api/v1/executions");
            assertThat(executions.statusCode()).isEqualTo(200);
            assertThat(executions.body()).contains("\"items\":[]");

            HttpResponse<String> logSearch = sendGet(freePort, "/ateng-job/api/v1/logs/search");
            assertThat(logSearch.statusCode()).isEqualTo(501);

            // 若当前 Fat Jar 通过 -Pbuild-ui 联编打包（内嵌 ateng-job-ui 含 index.html），强验 M3 控制台首页、
            // embed-sdk.js 与独立异步懒加载的 WorkflowDagCanvas JS/CSS chunk 均可通过 HTTP 正常访问
            List<String> builtUiAssets = listBuiltUiAssets(fatJar);
            if (!builtUiAssets.isEmpty()) {
                HttpResponse<String> consoleHtml = sendGet(freePort, "/ateng-job/");
                assertThat(consoleHtml.statusCode()).isEqualTo(200);
                assertThat(consoleHtml.body()).contains("<div id=\"root\">");

                HttpResponse<String> embedSdk = sendGet(freePort, "/ateng-job/embed-sdk.js");
                assertThat(embedSdk.statusCode()).isEqualTo(200);
                assertThat(embedSdk.body()).contains("AtengJobEmbed");

                String workflowCanvasJs = builtUiAssets.stream()
                        .filter(p -> p.startsWith("assets/WorkflowDagCanvas-") && p.endsWith(".js"))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError(
                                "联编 Fat Jar 的 ateng-job-ui 缺少 M3 工作流异步懒加载 chunk WorkflowDagCanvas-*.js，实际资源: "
                                        + builtUiAssets));
                String workflowCanvasCss = builtUiAssets.stream()
                        .filter(p -> p.startsWith("assets/WorkflowDagCanvas-") && p.endsWith(".css"))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError(
                                "联编 Fat Jar 的 ateng-job-ui 缺少 M3 工作流异步样式 chunk WorkflowDagCanvas-*.css，实际资源: "
                                        + builtUiAssets));

                HttpResponse<String> canvasJsResp = sendGet(freePort, "/ateng-job/" + workflowCanvasJs);
                assertThat(canvasJsResp.statusCode()).isEqualTo(200);
                assertThat(canvasJsResp.body()).isNotBlank();

                HttpResponse<String> canvasCssResp = sendGet(freePort, "/ateng-job/" + workflowCanvasCss);
                assertThat(canvasCssResp.statusCode()).isEqualTo(200);
                assertThat(canvasCssResp.body()).isNotBlank();
            }
        } finally {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static Path buildExternalDialectSpiJar(Path workDir, Path outputJar) throws Exception {
        Path srcDir = Files.createDirectories(workDir.resolve("ext-src/com/example/extdialect"));
        Path classesDir = Files.createDirectories(workDir.resolve("ext-classes"));

        String providerSource = """
                package com.example.extdialect;

                import io.github.atengk.job.storage.jdbc.dialect.DialectDetectionContext;
                import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
                import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
                import io.github.atengk.job.storage.jdbc.dialect.SqlDialectProvider;

                import java.sql.SQLException;

                public final class ExtLoaderDemoDialectProvider implements SqlDialectProvider {

                    @Override
                    public String name() {
                        return "ext-loader-demo";
                    }

                    @Override
                    public boolean supports(DialectDetectionContext context) {
                        return false;
                    }

                    @Override
                    public SqlDialect create() {
                        H2Dialect delegate = new H2Dialect();
                        return new SqlDialect() {
                            @Override
                            public String name() {
                                return "ext-loader-demo";
                            }

                            @Override
                            public String currentTimestampSql() {
                                return delegate.currentTimestampSql();
                            }

                            @Override
                            public boolean isUniqueConstraintViolation(SQLException ex) {
                                return delegate.isUniqueConstraintViolation(ex);
                            }

                            @Override
                            public boolean isTableAlreadyExists(SQLException ex) {
                                return delegate.isTableAlreadyExists(ex);
                            }

                            @Override
                            public boolean isColumnAlreadyExists(SQLException ex) {
                                return delegate.isColumnAlreadyExists(ex);
                            }

                            @Override
                            public String ddlResourcePath(String version) {
                                return delegate.ddlResourcePath(version);
                            }
                        };
                    }
                }
                """;
        Path javaFile = srcDir.resolve("ExtLoaderDemoDialectProvider.java");
        Files.writeString(javaFile, providerSource, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("需要 JDK 编译器以构造外置 SPI 测试 JAR").isNotNull();
        int rc = compiler.run(null, null, null,
                "--release", "17",
                "-encoding", "UTF-8",
                "-cp", System.getProperty("java.class.path"),
                "-d", classesDir.toString(),
                javaFile.toString());
        assertThat(rc).as("编译外置 SqlDialectProvider SPI 类失败").isZero();

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outputJar))) {
            try (Stream<Path> classFiles = Files.walk(classesDir)) {
                List<Path> files = classFiles.filter(Files::isRegularFile).toList();
                for (Path file : files) {
                    String entryName = classesDir.relativize(file).toString().replace('\\', '/');
                    jos.putNextEntry(new JarEntry(entryName));
                    jos.write(Files.readAllBytes(file));
                    jos.closeEntry();
                }
            }
            jos.putNextEntry(new JarEntry(
                    "META-INF/services/io.github.atengk.job.storage.jdbc.dialect.SqlDialectProvider"));
            jos.write("com.example.extdialect.ExtLoaderDemoDialectProvider\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return outputJar;
    }

    private static HttpResponse<String> sendGet(int port, String path) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(5))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> listBuiltUiAssets(Path fatJar) throws IOException {
        final String prefix = "META-INF/resources/ateng-job/";
        List<String> assets = new java.util.ArrayList<>();
        try (JarFile jarFile = new JarFile(fatJar.toFile())) {
            var entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.startsWith("BOOT-INF/lib/ateng-job-ui-") && name.endsWith(".jar")) {
                    try (JarInputStream nested = new JarInputStream(jarFile.getInputStream(entry))) {
                        JarEntry nestedEntry;
                        while ((nestedEntry = nested.getNextJarEntry()) != null) {
                            String nestedName = nestedEntry.getName();
                            if (!nestedEntry.isDirectory() && nestedName.startsWith(prefix)) {
                                assets.add(nestedName.substring(prefix.length()));
                            }
                        }
                    }
                }
            }
        }
        return assets.contains("index.html") ? List.copyOf(assets) : List.of();
    }

    private static Path findFatJar(Path targetDir) throws IOException {
        Path checksumsFile = targetDir.resolve("checksums.txt");
        if (Files.isRegularFile(checksumsFile)) {
            for (String line : Files.readAllLines(checksumsFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 2);
                if (parts.length == 2) {
                    Path candidate = targetDir.resolve(parts[1].trim());
                    if (Files.isRegularFile(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        try (Stream<Path> stream = Files.list(targetDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("ateng-job-server-")
                                && name.endsWith(".jar")
                                && !name.endsWith("-sources.jar")
                                && !name.endsWith("-javadoc.jar");
                    })
                    .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified()))
                    .orElseThrow(() -> new IllegalStateException("未在 " + targetDir + " 找到打包后的 ateng-job-server-*.jar"));
        }
    }

    private static boolean waitForReadiness(int port, Duration timeout, Process process) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                return false;
            }
            try {
                HttpResponse<String> resp = HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health/readiness"))
                                .timeout(Duration.ofSeconds(2))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    return true;
                }
            } catch (Exception ignored) {
                // 启动尚未就绪，短暂等待重试
            }
            Thread.sleep(300);
        }
        return false;
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }
}
