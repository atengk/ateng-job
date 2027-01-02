package io.github.atengk.job.core.model;

import io.github.atengk.job.core.spi.DefaultJobJsonCodec;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * {@code WorkerNode} 默认节点标识确定性防撞派生与运行环境观测元数据拼装工具（纯 JDK 17 零外部依赖）。
 *
 * <p>遵循 ADR-0016 约定：</p>
 * <ol>
 *   <li>显式配置的 {@code ateng.job.node-id} 始终享有最高优先级；</li>
 *   <li>未显式配置且存在明确固定 Web 监听端口（正整数，排除 {@code server.port=0}）时，
 *       派生重启稳定的 {@code <workerGroup>@<hostName>:<port>}，避免单机重启产生僵尸离线节点；</li>
 *   <li>非 Web 进程、随机端口或纯 Java 嵌入场景统一回落 {@code <workerGroup>@<hostName>-<8位短随机>}，
 *       保障同机多实例绝对不会碰撞 {@code ExecutionLease} 租约归属。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2027-01-02
 */
public final class NodeIdentitySupport {

    /**
     * 与数据库列 {@code ateng_job_worker_node.node_id VARCHAR(128)} 对齐的最大长度上限。
     */
    public static final int MAX_NODE_ID_LENGTH = 128;

    private static final HexFormat HEX = HexFormat.of();
    private static final DefaultJobJsonCodec JSON_CODEC = new DefaultJobJsonCodec();
    /**
     * 进程级启动标识（每次 JVM 进程重启唯一变化）：即使容器环境固定 PID=1 快速重启，
     * 也能让跨库服务端稳定识别新进程实例并以服务端权威时钟刷新 {@code started_at}。
     */
    private static final String PROCESS_BOOT_ID = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

    private NodeIdentitySupport() {
    }

    /**
     * 按配置优先级与端口防撞契约解析最终节点标识。
     *
     * @param configuredNodeId 显式配置的 {@code nodeId}（非空时须无控制字符且长度 {@code <= 128}，裁剪后原样返回）
     * @param workerGroup      当前节点所属工作组（为空时回退 {@link WorkerGroup#DEFAULT_NAME}）
     * @param hostName         主机名（为空时自动探测本机主机名）
     * @param fixedWebPort     明确的固定 Web 监听端口（{@code 1..65535}）；非 Web 进程或随机端口传 {@code null}
     * @return 规范化且长度 {@code <= 128} 的节点唯一标识
     */
    public static String resolveDefaultNodeId(String configuredNodeId,
                                              String workerGroup,
                                              String hostName,
                                              Integer fixedWebPort) {
        String explicit = validateExplicitNodeId(configuredNodeId);
        if (explicit != null) {
            return explicit;
        }
        String group = sanitizeToken(
                (workerGroup == null || workerGroup.isBlank()) ? WorkerGroup.DEFAULT_NAME : workerGroup,
                WorkerGroup.DEFAULT_NAME
        );
        String host = sanitizeToken(
                (hostName == null || hostName.isBlank()) ? detectLocalHostName() : hostName,
                "localhost"
        );
        if (fixedWebPort != null && fixedWebPort > 0 && fixedWebPort <= 65535) {
            String candidate = group + "@" + host + ":" + fixedWebPort;
            return fitLengthWithStableHash(candidate, ":" + fixedWebPort);
        }
        String randomSuffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String candidate = group + "@" + host + "-" + randomSuffix;
        return fitLengthWithStableHash(candidate, "-" + randomSuffix);
    }

    /**
     * 校验可选显式 {@code nodeId}：先在裁剪前拦截控制字符/换行符，再校验裁剪后长度不超过
     * {@link #MAX_NODE_ID_LENGTH}（与 {@code ateng_job_worker_node.node_id VARCHAR(128)} 对齐）。
     *
     * @param configuredNodeId 原始配置值（可为 {@code null} 或纯空格空白）
     * @return 非空时返回裁剪后的合法 {@code nodeId}，为空白时返回 {@code null}
     */
    public static String validateExplicitNodeId(String configuredNodeId) {
        if (configuredNodeId == null) {
            return null;
        }
        rejectControlChars(configuredNodeId, "nodeId");
        String trimmed = configuredNodeId.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_NODE_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "nodeId 长度不能超过 " + MAX_NODE_ID_LENGTH + " 个字符（当前 " + trimmed.length() + "）");
        }
        return trimmed;
    }

    /**
     * 拒绝字符串中包含任何 ISO 控制字符（含 {@code \r}、{@code \n}、{@code \t}、{@code \0} 与 DEL），
     * 防止 HTTP 请求头/路径注入或脏标识写入数据库。
     *
     * @param value     待检文本（为 {@code null} 时跳过）
     * @param fieldName 字段名称（用于异常消息定位）
     */
    public static void rejectControlChars(String value, String fieldName) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isISOControl(ch)) {
                throw new IllegalArgumentException(fieldName + " 不允许包含控制字符或换行符");
            }
        }
    }

    /**
     * 构造持久化至 {@code ateng_job_worker_node.runtime_metadata} 的只读进程环境 JSON。
     *
     * @param appName              可选应用名称（如 {@code spring.application.name}）
     * @param appVersion           可选业务应用版本号
     * @param sdkVersion           可选 {@code ateng-job} SDK/服务端版本号
     * @param port                 可选监听端口（正整数）
     * @param virtualThreadsActive 当前引擎是否已实际激活虚拟线程执行器
     * @return 标准 JSON 字符串
     */
    public static String buildRuntimeMetadataJson(String appName,
                                                  String appVersion,
                                                  String sdkVersion,
                                                  Integer port,
                                                  boolean virtualThreadsActive) {
        Map<String, Object> meta = new LinkedHashMap<>();
        putIfNonBlank(meta, "appName", appName);
        putIfNonBlank(meta, "appVersion", appVersion);
        putIfNonBlank(meta, "sdkVersion", sdkVersion != null && !sdkVersion.isBlank() ? sdkVersion : detectSdkVersion());
        if (port != null && port > 0 && port <= 65535) {
            meta.put("port", port);
        }
        try {
            meta.put("pid", ProcessHandle.current().pid());
        } catch (RuntimeException ignored) {
            // 某些受限沙箱环境可能不支持读取 PID，安全跳过
        }
        meta.put("bootId", PROCESS_BOOT_ID);
        putIfNonBlank(meta, "javaVersion", System.getProperty("java.version"));
        putIfNonBlank(meta, "osName", System.getProperty("os.name"));
        putIfNonBlank(meta, "osArch", System.getProperty("os.arch"));
        meta.put("virtualThreadsActive", virtualThreadsActive);
        return JSON_CODEC.toJson(meta);
    }

    /**
     * 解析 {@code server.port} 文本为有效固定监听端口；空串在 Web 模式下回退 {@code 8080}，
     * 显式 {@code 0} 或非正数返回 {@code null}（触发短随机后缀防撞）。
     *
     * @param rawPort       配置文本（可为空）
     * @param webAppContext 是否运行于明确 Web 应用容器（非 {@code WebApplicationType.NONE}）
     * @return 固定有效端口或 {@code null}
     */
    public static Integer resolveFixedWebPort(String rawPort, boolean webAppContext) {
        if (!webAppContext) {
            return null;
        }
        if (rawPort == null || rawPort.isBlank()) {
            return 8080;
        }
        try {
            int parsed = Integer.parseInt(rawPort.trim());
            return (parsed > 0 && parsed <= 65535) ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String detectLocalHostName() {
        try {
            String name = InetAddress.getLocalHost().getHostName();
            if (name != null && !name.isBlank()) {
                return name;
            }
        } catch (Exception ignored) {
            // 回落环境变量
        }
        String envHost = System.getenv("HOSTNAME");
        if (envHost != null && !envHost.isBlank()) {
            return envHost;
        }
        String computerName = System.getenv("COMPUTERNAME");
        if (computerName != null && !computerName.isBlank()) {
            return computerName;
        }
        return "localhost";
    }

    private static String detectSdkVersion() {
        Package pkg = NodeIdentitySupport.class.getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null && !pkg.getImplementationVersion().isBlank()) {
            return pkg.getImplementationVersion();
        }
        return null;
    }

    private static void putIfNonBlank(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value.trim());
        }
    }

    private static String sanitizeToken(String raw, String fallback) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if ((ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '.' || ch == '-' || ch == '_') {
                sb.append(ch);
            } else if (!Character.isWhitespace(ch) && !Character.isISOControl(ch)) {
                sb.append('-');
            }
        }
        return sb.length() > 0 ? sb.toString() : fallback;
    }

    private static String fitLengthWithStableHash(String candidate, String preservedTail) {
        if (candidate.length() <= MAX_NODE_ID_LENGTH) {
            return candidate;
        }
        String hash8 = shortSha256(candidate);
        String tail = "-" + hash8 + preservedTail;
        int prefixLimit = Math.max(1, MAX_NODE_ID_LENGTH - tail.length());
        return candidate.substring(0, prefixLimit) + tail;
    }

    private static String shortSha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 必须内置 SHA-256 算法", e);
        }
    }
}
