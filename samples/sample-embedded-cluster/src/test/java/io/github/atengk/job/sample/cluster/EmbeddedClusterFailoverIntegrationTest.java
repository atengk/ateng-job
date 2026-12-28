package io.github.atengk.job.sample.cluster;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.tools.Server;
import org.junit.jupiter.api.Test;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 3 独立子 JVM 进程嵌入式集群集成测试。
 *
 * <p>基于本机随机端口 H2 TCP Server 共享同一数据库，启动 3 个独立 JVM 进程，验证：</p>
 * <ol>
 *   <li>3 副本全部就绪并在 {@code ateng_job_worker_node} 注册为 {@code ONLINE}；</li>
 *   <li>批量派发 18 条任务零重复完成且分布于 {@code >= 2} 个不同节点；</li>
 *   <li>对正在执行长任务的持有节点执行真实 {@code destroyForcibly()} 强杀后，
 *       存活节点在租约过期后自动回收并接管完成（{@code attempt == 2}、{@code failoverAttempts == 1}、
 *       新 {@code leaseOwner != crashedOwner} 且强杀节点标为 {@code OFFLINE}）。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-28
 */
class EmbeddedClusterFailoverIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    private record NodeHandle(String nodeId, int port, Process process) {
    }

    @Test
    void runsThreeIndependentJvmNodesWithLoadBalancingAndKillFailover() throws Exception {
        Server h2Tcp = Server.createTcpServer("-tcp", "-tcpPort", "0", "-ifNotExists").start();
        String dbName = "cluster_it_" + UUID.randomUUID().toString().replace("-", "");
        String jdbcUrl = "jdbc:h2:tcp://127.0.0.1:" + h2Tcp.getPort() + "/mem:" + dbName + ";DB_CLOSE_DELAY=-1";

        Path argFile = Files.createTempFile("ateng-job-cluster-cp-", ".argfile");
        Map<String, NodeHandle> nodes = new LinkedHashMap<>();
        try {
            String cp = System.getProperty("java.class.path");
            // 使用 @argfile 传递长 classpath，避免触发 Windows CreateProcess 32KB 命令行长度上限
            String quotedCp = "\"" + cp.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
            Files.writeString(argFile, "-cp\n" + quotedCp + "\n", StandardCharsets.UTF_8);

            for (int i = 1; i <= 3; i++) {
                String nodeId = "cluster-node-" + i;
                int port = findFreePort();
                Process proc = startNodeProcess(argFile, jdbcUrl, nodeId, port);
                nodes.put(nodeId, new NodeHandle(nodeId, port, proc));
            }

            // 1. 等待 3 个节点 HTTP 健康检查全部 UP
            for (NodeHandle node : nodes.values()) {
                awaitNodeReady(node, Duration.ofSeconds(45));
            }

            NodeHandle coordinator = nodes.get("cluster-node-1");
            awaitAllThreeNodesOnline(coordinator.port(), Duration.ofSeconds(15));

            // 2. 派发 18 条短任务验证并发抢占与负载均衡
            HttpResponse<String> batchResp = post(coordinator.port(), "/cluster/dispatch-batch?count=18&sleepMs=120");
            assertThat(batchResp.statusCode()).isEqualTo(200);
            JsonNode batchJson = MAPPER.readTree(batchResp.body());
            List<String> batchIds = new ArrayList<>();
            batchJson.path("executionIds").forEach(n -> batchIds.add(n.asText()));
            assertThat(batchIds).hasSize(18);

            Set<String> distinctOwners = new LinkedHashSet<>();
            for (String id : batchIds) {
                JsonNode terminal = awaitExecutionStatus(coordinator.port(), id, "SUCCEEDED", Duration.ofSeconds(25));
                String summary = terminal.path("resultSummary").asText();
                assertThat(summary).startsWith("executed-by:");
                distinctOwners.add(terminal.path("leaseOwner").asText());
            }
            assertThat(distinctOwners)
                    .as("18 条并发任务应分布到至少 2 个不同集群节点")
                    .hasSizeGreaterThanOrEqualTo(2);

            // 3. 派发长任务并强杀实际持有 ExecutionLease 的节点进程
            HttpResponse<String> foResp = post(coordinator.port(), "/cluster/dispatch-failover?holdMs=30000");
            assertThat(foResp.statusCode()).isEqualTo(200);
            String foExecId = MAPPER.readTree(foResp.body()).path("executionId").asText();

            JsonNode runningSnap = awaitExecutionStatus(coordinator.port(), foExecId, "RUNNING", Duration.ofSeconds(15));
            String crashedOwner = runningSnap.path("leaseOwner").asText();
            assertThat(nodes).containsKey(crashedOwner);

            NodeHandle crashedNode = nodes.get(crashedOwner);
            crashedNode.process().destroyForcibly();
            crashedNode.process().waitFor();

            NodeHandle survivor = nodes.values().stream()
                    .filter(n -> !n.nodeId().equals(crashedOwner))
                    .findFirst()
                    .orElseThrow();

            // 4. 等待存活节点收回过期租约、重派完成接管，并将强杀节点标记为 OFFLINE
            JsonNode recovered = awaitExecutionStatus(survivor.port(), foExecId, "SUCCEEDED", Duration.ofSeconds(25));
            assertThat(recovered.path("attempt").asInt()).isEqualTo(2);
            assertThat(recovered.path("failoverAttempts").asInt()).isEqualTo(1);
            assertThat(recovered.path("leaseOwner").asText()).isNotBlank().isNotEqualTo(crashedOwner);
            assertThat(recovered.path("resultSummary").asText())
                    .startsWith("recovered-by:" + recovered.path("leaseOwner").asText() + ":attempt=2");

            awaitNodeOffline(survivor.port(), crashedOwner, Duration.ofSeconds(15));
        } finally {
            for (NodeHandle node : nodes.values()) {
                if (node.process().isAlive()) {
                    node.process().destroyForcibly();
                }
            }
            Files.deleteIfExists(argFile);
            h2Tcp.stop();
        }
    }

    private static Process startNodeProcess(Path argFile, String jdbcUrl, String nodeId, int port) throws IOException {
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        List<String> cmd = List.of(
                javaBin,
                "-Xms64m",
                "-Xmx128m",
                "@" + argFile.toAbsolutePath(),
                ClusterNodeApplication.class.getName(),
                "--server.port=" + port,
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--ateng.job.node-id=" + nodeId,
                "--ateng.job.scheduler.enabled=true",
                "--ateng.job.scheduler.scan-interval=150ms",
                "--ateng.job.scheduler.lease-sweep-interval=300ms",
                "--ateng.job.scheduler.worker-offline-threshold=3s",
                "--ateng.job.worker.enabled=true",
                "--ateng.job.worker.max-concurrency=3",
                "--ateng.job.worker.lease-duration=2s",
                "--ateng.job.worker.heartbeat-interval=500ms",
                "--ateng.job.worker.poll-min-backoff=40ms",
                "--ateng.job.worker.poll-max-backoff=100ms",
                "--ateng.job.console.enabled=false",
                "--ateng.job.retention.enabled=false"
        );
        return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    private static void awaitNodeReady(NodeHandle node, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!node.process().isAlive()) {
                throw new AssertionError("集群子节点提前退出: " + node.nodeId() + ", exit=" + node.process().exitValue());
            }
            try {
                HttpResponse<String> resp = get(node.port(), "/actuator/health");
                if (resp.statusCode() == 200 && resp.body().contains("\"UP\"")) {
                    return;
                }
            } catch (Exception ignored) {
                // 节点仍在启动中
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待节点就绪超时: " + node.nodeId());
    }

    private static void awaitAllThreeNodesOnline(int port, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> resp = get(port, "/cluster/nodes");
            if (resp.statusCode() == 200) {
                JsonNode arr = MAPPER.readTree(resp.body());
                long online = 0;
                for (JsonNode item : arr) {
                    if ("ONLINE".equals(item.path("status").asText())) {
                        online++;
                    }
                }
                if (online == 3) {
                    return;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 3 个 WorkerNode 注册 ONLINE 超时");
    }

    private static void awaitNodeOffline(int port, String crashedNodeId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> resp = get(port, "/cluster/nodes");
            if (resp.statusCode() == 200) {
                for (JsonNode item : MAPPER.readTree(resp.body())) {
                    if (crashedNodeId.equals(item.path("nodeId").asText())
                            && "OFFLINE".equals(item.path("status").asText())) {
                        return;
                    }
                }
            }
            Thread.sleep(250);
        }
        throw new AssertionError("等待强杀节点标记为 OFFLINE 超时: " + crashedNodeId);
    }

    private static JsonNode awaitExecutionStatus(int port, String execId, String expected, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            HttpResponse<String> resp = get(port, "/cluster/executions/" + execId);
            if (resp.statusCode() == 200) {
                last = MAPPER.readTree(resp.body());
                if (expected.equals(last.path("status").asText())) {
                    return last;
                }
            }
            Thread.sleep(150);
        }
        throw new AssertionError("等待执行状态 " + expected + " 超时: id=" + execId + ", last=" + last);
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String path) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
