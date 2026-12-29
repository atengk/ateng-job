# 嵌入式多副本集群与 Failover 实战

> **场景痛点**：将任务调度直接嵌入多副本 Spring Boot 业务微服务时，团队最担心四件事：多副本会不会重复抢到同一条任务？某个业务 Pod 突然 `OOMKill` / `SIGKILL` 宕机后任务会不会永远卡死在 `RUNNING`？宿主存在多个 `DataSource` 时怎么精准绑定调度表所在库？不同微服务怎么避免互相误抢对方的任务？

AtengJob 嵌入式模式无需任何独立调度中心、Redis 或 ZooKeeper，直接依托关系数据库热冷双表、`FOR UPDATE SKIP LOCKED` / ANSI 乐观锁 CAS 以及 `ExecutionLease` 心跳租约即可原生实现 Active-Active 多活集群与秒级宕机自愈。

## 1. 3 副本嵌入式集群与强杀 Failover 实跑演练

仓库内置完整的 3 副本可运行集群示例 [`samples/sample-embedded-cluster`](https://github.com/atengk/ateng-job/tree/main/samples/sample-embedded-cluster)，直接拉起 1 个 PostgreSQL 16 与 3 个对等嵌入式业务副本，真实演练并发均衡抢占与 `SIGKILL` 宕机回收：

```bash
# 1. 打包 3 副本示例应用
./mvnw -B -pl samples/sample-embedded-cluster -am package -DskipTests

# 2. 启动 PostgreSQL 16 + 3 个嵌入式业务副本（暴露端口 18101 / 18102 / 18103）
docker compose -f samples/sample-embedded-cluster/docker-compose.yml up -d

# 3. 核验 3 个 ONLINE 节点均已完成心跳登记
curl -s http://127.0.0.1:18101/cluster/nodes

# 4. 一次性同事务派发 18 条均衡短任务，观察三副本无重复并发消费
curl -s -X POST "http://127.0.0.1:18101/cluster/dispatch-batch?count=18&sleepMs=120"
```

预期验证结果：
- `GET /cluster/nodes` 返回 3 个处于 `ONLINE` 状态的嵌入式副本（含各自 `nodeId`、角色掩码与活跃槽位）；
- `POST /cluster/dispatch-batch` 返回 18 条已入队 `executionId`，所有任务在 3 个副本间均衡认领、零重复执行并全部进入终态 `SUCCEEDED`。

<DocShot
  src="/images/screenshots/nodes-cluster.png"
  alt="PostgreSQL 16 多工作组集群节点监控视图"
  caption="图 1：集群节点页——直连 PostgreSQL 16 的多工作组集群实时展示 ONLINE 心跳、优雅停机 OFFLINE 状态、角色掩码、并发槽位水位与处理器清单"
/>

### 免 Docker Compose 直连外部数据库运行 3 副本（`run-cluster.sh`）

若你本地已有 PostgreSQL、MySQL 8、MariaDB 或达梦 DM8 实例，可直接通过配套脚本 `samples/sample-embedded-cluster/run-cluster.sh` 一键拉起 3 个本地 JVM 嵌入式副本进行均衡认领与强杀测试：

```bash
# 预览启动参数与 3 个节点端口分配（零外部依赖）
bash samples/sample-embedded-cluster/run-cluster.sh --dry-run

# 传入外部数据库连接串实跑 3 个 JVM 副本
SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/ateng_job" \
SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
bash samples/sample-embedded-cluster/run-cluster.sh
```

> 自动化回归测试同样内置真实 3-JVM 进程强杀测试（`EmbeddedClusterFailoverTest`），每次 `./mvnw verify` 都会端到端验证租约过期回收与零重复执行。

### 强杀宕机 Failover 验证原理

当副本 A 正在执行某条耗时任务时，若直接对其执行 `docker kill -s SIGKILL <container>`：
1. 副本 A 的租约心跳中断，热表 `ateng_job_execution_active.lease_until` 到期过期；
2. 其他存活副本（副本 B 或 C）的周期巡检线程（`lease-sweep-interval`，默认 `15s`）自动扫描过期租约；
3. 当已尝试次数未超过 `failoverMaxRetries`（默认 `1`）时，存活节点原子回收租约并重新放回 `PENDING` 队列，由任意健康副本接管执行，且 `attempt` 递增为 `2`（保留原 `attempt=1` 失败前的全部结构化日志）；
4. 若业务任务严格不可重试，可在 `@AtengJob(failoverMaxRetries = 0)` 或控制台将其显式置为 `0`，租约过期后直接收口为终态 `FAILED (error_code = 'LEASE_EXPIRED')`。

## 2. 嵌入式生产配置最佳实践

```yaml
ateng:
  job:
    # 1. 生产务必注入稳定的副本标识（如 Pod 名或主机名），便于日志溯源与节点观测
    node-id: ${HOSTNAME:order-service-1}
    # 2. 按业务服务维度设置清晰的工作组；未在 @AtengJob 上显式覆写时自动继承该值
    worker-group: orders
    # 3. 生产关闭自动建表，使用 scripts/export-ddl.sh 交付 DBA 预先建表
    schema:
      auto-migrate: false
    # 4. 视目标数据库开启适配能力（PostgreSQL 直连或 Session 池可开启秒级唤醒）
    wakeup:
      postgres-listen-enabled: false
    worker:
      max-concurrency: 8
      lease-duration: 60s
      heartbeat-interval: 15s
      shutdown-timeout: 20s
```

### 关键生产加固要点

- **多数据源宿主精准绑定（`atengJobDataSource`）**：若业务系统同时配置了多个 `DataSource`（如主业务库 + 报表库 + 独立调度库），只需注册名为 `atengJobDataSource` 的专用 `DataSource` Bean，自动装配将优先绑定该 Bean（无该名称时才回退单一或 `@Primary` `DataSource`）；若使用 `TransactionalEnqueue` 与业务表同事务入队，则确保 `atengJobDataSource` 与业务 `@Transactional` 使用同一个数据源与 `PlatformTransactionManager`。
- **`@AtengJob` 自动继承工作组**：当 `@AtengJob(name = "order-timeout")` 未显式设置 `workerGroup`（保持空字符串默认值）时，自动装配层会自动继承 `ateng.job.worker-group`（缺省为 `default`），无需在每个任务注解上重复书写微服务分组名。
- **并发防重叠与退避默认护栏**：全链路默认 `OverlappingPolicy.SKIP`（防止慢任务重入打爆下游）与 `retryBackoffMs = 5000ms`（避免瞬时抖动立刻打满重试风暴）。
- **优雅停机排空**：业务副本滚动发布收到 `SIGTERM` 时，引擎会立即停止认领新任务，等待在途任务在 `ateng.job.worker.shutdown-timeout` 内自然完成并将节点状态标记为 `OFFLINE`；请保证 `shutdown-timeout < spring.lifecycle.timeout-per-shutdown-phase < K8s terminationGracePeriodSeconds`。
- **数据库连接池与节点规模核算**：高并发虚拟线程执行下（如 `worker.max-concurrency: 64`），双节点压测实测 PostgreSQL 活跃连接可达 `44~60`。生产规划须满足 `连接池上限 × 节点副本数 < 数据库 max_connections`（并预留业务自身与运维连接余量）。
- **避免单定义热点行争抢**：即使开启 `OverlappingPolicy.CONCURRENT`，同一 `definition_key` 下的所有并发 Worker 仍需竞争更新同一行 `ateng_job_definition.running_count`（双节点实测单定义 `CONCURRENT` 2,000 并发吞吐约 `37 exec/s`，低于 1,000 个独立定义的 `50 exec/s`）。超高吞吐场景建议按业务分片拆分多个定义键，或合理调大 `worker.claim-batch-size` 摊薄锁竞争。
- **控制台与业务流量解耦**：若不希望每个业务副本都对外暴露控制台页面，可在普通业务副本关闭 `ateng.job.console.enabled: false`，仅在管理后台网关节点（或独立 `ateng-job-server`）开启控制台与调度巡检，并继续通过宿主 Spring Security / Sa-Token 与免登 `iframe` 接入（详见 [宿主权限、独立鉴权与免登 iframe](../guide/host-integration.md)）。
