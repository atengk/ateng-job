package io.github.atengk.job.core.id;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link BizKeyHasher} 单元测试：验证空值放行、长度前缀定界防碰撞与租户隔离。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class BizKeyHasherTest {

    @Test
    void returnsNullWhenBizKeyIsNullEmptyOrBlank() {
        assertThat(BizKeyHasher.hashOrNull("default", "order-timeout", null)).isNull();
        assertThat(BizKeyHasher.hashOrNull("default", "order-timeout", "")).isNull();
        assertThat(BizKeyHasher.hashOrNull("default", "order-timeout", "   \t\n ")).isNull();
    }

    @Test
    void producesDeterministic64CharLowercaseHexDigest() {
        String h1 = BizKeyHasher.hashOrNull("t1", "order-timeout", "order-1001");
        String h2 = BizKeyHasher.hashOrNull("t1", "order-timeout", "order-1001");

        assertThat(h1).isEqualTo(h2)
                .hasSize(64)
                .matches("^[0-9a-f]{64}$");
    }

    @Test
    void isolatesTenantsAndPreventsDelimiterCollision() {
        String tenantA = BizKeyHasher.hashOrNull("tenant-a", "order-timeout", "order-1001");
        String tenantB = BizKeyHasher.hashOrNull("tenant-b", "order-timeout", "order-1001");
        assertThat(tenantA).isNotEqualTo(tenantB);

        // 长度前缀定界必须区分拼接后字节序列相同的不同字段划分
        String split1 = BizKeyHasher.hashOrNull("a", "bc", "d");
        String split2 = BizKeyHasher.hashOrNull("ab", "c", "d");
        String split3 = BizKeyHasher.hashOrNull("a:b", "c", "d");
        String split4 = BizKeyHasher.hashOrNull("a", "b:c", "d");
        assertThat(split1).isNotEqualTo(split2);
        assertThat(split3).isNotEqualTo(split4);
    }

    @Test
    void rejectsNullTenantOrDefinitionKeyWhenBizKeyIsPresent() {
        assertThatThrownBy(() -> BizKeyHasher.hashOrNull(null, "job", "k1"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> BizKeyHasher.hashOrNull("t1", null, "k1"))
                .isInstanceOf(NullPointerException.class);
    }
}
