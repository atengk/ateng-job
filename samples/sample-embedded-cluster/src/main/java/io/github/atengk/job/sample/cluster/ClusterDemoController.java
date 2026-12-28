package io.github.atengk.job.sample.cluster;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.engine.JobEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 3 副本嵌入式集群演示与观测接口。
 *
 * @author Ateng
 * @since 2026-12-28
 */
@RestController
@RequestMapping("/cluster")
public class ClusterDemoController {

    private final JobEngine jobEngine;
    private final JobClient jobClient;
    private final WorkerNodeStore workerNodeStore;
    private final JobJsonCodec jsonCodec;

    public ClusterDemoController(JobEngine jobEngine,
                                 JobClient jobClient,
                                 WorkerNodeStore workerNodeStore,
                                 JobJsonCodec jsonCodec) {
        this.jobEngine = jobEngine;
        this.jobClient = jobClient;
        this.workerNodeStore = workerNodeStore;
        this.jsonCodec = jsonCodec;
    }

    @GetMapping("/info")
    public Map<String, Object> info() {
        return Map.of(
                "nodeId", jobEngine.config().nodeId(),
                "workerGroup", jobEngine.config().workerGroup(),
                "activeExecutions", jobEngine.activeExecutionCount(),
                "maxConcurrency", jobEngine.maxConcurrency(),
                "running", jobEngine.isRunning()
        );
    }

    @GetMapping("/nodes")
    public List<WorkerNodeInfo> nodes() {
        return workerNodeStore.findAll();
    }

    @PostMapping("/dispatch-batch")
    public Map<String, Object> dispatchBatch(
            @RequestParam(defaultValue = "18") int count,
            @RequestParam(defaultValue = "120") long sleepMs) {
        int bounded = Math.max(1, Math.min(count, 100));
        List<String> ids = new ArrayList<>(bounded);
        for (int i = 1; i <= bounded; i++) {
            String paramsJson = jsonCodec.toJson(new ClusterDemoJobs.BatchWorkParam("ITEM-" + i, sleepMs));
            String id = jobClient.enqueue(EnqueueRequest.immediate(
                    "cluster-balanced-work",
                    new RawJson(paramsJson)
            ));
            ids.add(id);
        }
        return Map.of("submitted", ids.size(), "executionIds", ids);
    }

    @PostMapping("/dispatch-failover")
    public Map<String, Object> dispatchFailover(@RequestParam(defaultValue = "30000") long holdMs) {
        String paramsJson = jsonCodec.toJson(new ClusterDemoJobs.FailoverWorkParam(holdMs));
        String id = jobClient.enqueue(EnqueueRequest.immediate(
                "cluster-failover-work",
                new RawJson(paramsJson)
        ));
        return Map.of("executionId", id, "holdMs", holdMs);
    }

    @GetMapping("/executions/{id}")
    public ResponseEntity<JobExecution> execution(@PathVariable String id) {
        return jobClient.findExecution(id)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
