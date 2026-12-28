# sample-embedded-cluster（3 副本同库嵌入式集群与强杀 Failover 实战示例）

## 场景痛点

团队在业务服务多副本部署时，常担心定时任务被重复触发、缺少负载均衡，或某个节点突然被 `SIGKILL` / OOM 强杀后在途任务永久卡死在 `RUNNING` 状态。本示例无需部署独立调度中心、Redis 或 ZooKeeper，直接用 3 个直连同一关系数据库的嵌入式副本演示 Active-Active 并发抢占负载均衡与 `ExecutionLease` 自动 Failover 自愈。

## 最小启动方式

```bash
# 1. 构建示例可执行 Fat Jar
./mvnw -B -pl samples/sample-embedded-cluster -am package -DskipTests

# 2. Docker Compose 模式：拉起 PostgreSQL 16 + 3 副本（18101/18102/18103）
docker compose -f samples/sample-embedded-cluster/docker-compose.yml up -d

# 3. 本地直连模式：连接已有数据库启动 3 副本（预览命令可追加 --dry-run）
bash samples/sample-embedded-cluster/run-cluster.sh --dry-run
bash samples/sample-embedded-cluster/run-cluster.sh \
  --jdbc-url "jdbc:postgresql://127.0.0.1:5432/ateng_job" \
  --db-user "ateng_job" \
  --db-pass "YOUR_DB_PASSWORD"
```

## 负载均衡与强杀 Failover 演练

```bash
# 1. 查看 3 个在线 WorkerNode 心跳注册状态
curl http://127.0.0.1:18101/cluster/nodes

# 2. 批量派发 18 条短任务，观察被多个节点并发均衡认领
curl -X POST "http://127.0.0.1:18101/cluster/dispatch-batch?count=18&sleepMs=120"

# 3. 派发 1 条长任务演示强杀接管
curl -X POST "http://127.0.0.1:18101/cluster/dispatch-failover?holdMs=30000"
# 查询 leaseOwner，对对应节点执行 kill -9 <PID>（或 docker kill），等待 3~5 秒后重查：
curl "http://127.0.0.1:18102/cluster/executions/EXECUTION_ID"
```

## 预期输出

- `/cluster/nodes` 初始返回 3 条 `status: "ONLINE"` 记录；
- 18 条 `cluster-balanced-work` 全部收敛 `SUCCEEDED`，`resultSummary` 分布于多个不同 `cluster-node-*` 节点且零重复执行；
- 被强杀节点在 `workerOfflineThreshold` 后自动标记为 `OFFLINE`；
- 长任务在租约过期后被存活节点收回并重跑，最终收敛为 `status: "SUCCEEDED"`、`attempt: 2`、`failoverAttempts: 1`，`leaseOwner` 切换为新接管节点。

> 自动化验证：运行 `./mvnw -B -pl samples/sample-embedded-cluster -am test` 将通过 `EmbeddedClusterFailoverIntegrationTest` 自动启动 H2 TCP Server 与 3 个真实独立子 JVM 进程并执行真实 `destroyForcibly()` 强杀接管断言。
