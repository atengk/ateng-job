package io.github.atengk.job.core.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link NodeIdentitySupport} 默认节点标识防撞派生与运行环境元数据构造单元测试。
 *
 * @author Ateng
 * @since 2027-01-02
 */
class NodeIdentitySupportTest {

    @Test
    void respectsExplicitNodeIdAboveEverythingElse() {
        String id = NodeIdentitySupport.resolveDefaultNodeId("custom-pod-1", "order", "host-a", 8080);
        assertThat(id).isEqualTo("custom-pod-1");
        String maxLen = "n".repeat(NodeIdentitySupport.MAX_NODE_ID_LENGTH);
        assertThat(NodeIdentitySupport.resolveDefaultNodeId(maxLen, "order", "host-a", 8080)).isEqualTo(maxLen);
    }

    @Test
    void rejectsOverlongOrControlCharExplicitNodeId() {
        String tooLong = "n".repeat(NodeIdentitySupport.MAX_NODE_ID_LENGTH + 1);
        assertThatThrownBy(() -> NodeIdentitySupport.resolveDefaultNodeId(tooLong, "order", "host-a", 8080))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("128");
        assertThatThrownBy(() -> NodeIdentitySupport.resolveDefaultNodeId("node-1\r\n", "order", "host-a", 8080))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
        assertThatThrownBy(() -> NodeIdentitySupport.resolveDefaultNodeId("\t", "order", "host-a", 8080))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
    }

    @Test
    void derivesDeterministicNodeIdWhenFixedWebPortIsPresent() {
        String first = NodeIdentitySupport.resolveDefaultNodeId(null, "solid-server", "kongyu", 8080);
        String second = NodeIdentitySupport.resolveDefaultNodeId("   ", "solid-server", "kongyu", 8080);
        String otherPort = NodeIdentitySupport.resolveDefaultNodeId(null, "solid-server", "kongyu", 8081);

        assertThat(first).isEqualTo("solid-server@kongyu:8080");
        assertThat(second).isEqualTo(first);
        assertThat(otherPort).isEqualTo("solid-server@kongyu:8081").isNotEqualTo(first);
    }

    @Test
    void fallsBackToReadableShortRandomIdWhenPortIsAbsentOrZero() {
        assertThat(NodeIdentitySupport.resolveFixedWebPort(null, true)).isEqualTo(8080);
        assertThat(NodeIdentitySupport.resolveFixedWebPort("8090", true)).isEqualTo(8090);
        assertThat(NodeIdentitySupport.resolveFixedWebPort("0", true)).isNull();
        assertThat(NodeIdentitySupport.resolveFixedWebPort("8080", false)).isNull();

        String a = NodeIdentitySupport.resolveDefaultNodeId(null, "order", "host-1", null);
        String b = NodeIdentitySupport.resolveDefaultNodeId(null, "order", "host-1", null);
        assertThat(a).matches("order@host-1-[0-9a-f]{8}");
        assertThat(b).matches("order@host-1-[0-9a-f]{8}");
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void truncatesOverlongHostNameWithStableHashWithinColumnLimit() {
        String longHost = "h".repeat(140);
        String first = NodeIdentitySupport.resolveDefaultNodeId(null, "order-service", longHost, 8080);
        String second = NodeIdentitySupport.resolveDefaultNodeId(null, "order-service", longHost, 8080);
        assertThat(first).hasSizeLessThanOrEqualTo(NodeIdentitySupport.MAX_NODE_ID_LENGTH)
                .endsWith(":8080")
                .isEqualTo(second);
    }

    @Test
    void buildsRuntimeMetadataJsonWithEnvironmentFields() {
        String json = NodeIdentitySupport.buildRuntimeMetadataJson("demo-app", "1.2.3", "1.1.0", 8080, true);
        assertThat(json)
                .contains("\"appName\":\"demo-app\"")
                .contains("\"appVersion\":\"1.2.3\"")
                .contains("\"sdkVersion\":\"1.1.0\"")
                .contains("\"port\":8080")
                .contains("\"virtualThreadsActive\":true")
                .contains("\"javaVersion\"")
                .contains("\"osName\"")
                .contains("\"pid\"")
                .contains("\"bootId\"");
        // 同进程多次构造保持 bootId 稳定，确保稳定运行期心跳不会误刷 started_at
        assertThat(NodeIdentitySupport.buildRuntimeMetadataJson("demo-app", "1.2.3", "1.1.0", 8080, true))
                .isEqualTo(json);
    }
}
