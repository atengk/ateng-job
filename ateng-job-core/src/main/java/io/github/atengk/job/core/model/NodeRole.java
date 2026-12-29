package io.github.atengk.job.core.model;

import java.util.Set;

/**
 * 节点三正交运行角色枚举，支持按位掩码登记至 {@code ateng_job_worker_node.roles_mask}。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum NodeRole {

    SCHEDULER(1),
    WORKER(1 << 1),
    CONSOLE(1 << 2);

    private final int bit;

    NodeRole(int bit) {
        this.bit = bit;
    }

    public int bit() {
        return bit;
    }

    /**
     * 将角色集合编码为整数字段掩码。
     *
     * @param roles 角色集合，允许为空
     * @return 按位或后的角色掩码
     */
    public static int toMask(Set<NodeRole> roles) {
        if (roles == null || roles.isEmpty()) {
            return 0;
        }
        int mask = 0;
        for (NodeRole role : roles) {
            mask |= role.bit;
        }
        return mask;
    }

    /**
     * 判断角色掩码中是否包含指定角色。
     *
     * @param mask 节点角色位掩码
     * @param role 目标角色
     * @return 包含该角色返回 {@code true}
     */
    public static boolean hasRole(int mask, NodeRole role) {
        return role != null && (mask & role.bit) != 0;
    }
}
