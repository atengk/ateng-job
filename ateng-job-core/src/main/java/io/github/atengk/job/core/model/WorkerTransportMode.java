package io.github.atengk.job.core.model;

/**
 * {@code WorkerNode} 与调度存储/调度中心的通信接入模式，对应 {@code ateng_job_worker_node.transport_mode}。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public enum WorkerTransportMode {

    /**
     * 同库嵌入式直连 JDBC 模式（默认）。
     */
    DIRECT_JDBC,

    /**
     * 跨库远程节点单向出站 HTTP 长轮询拉取模式。
     */
    HTTP_PULL
}
