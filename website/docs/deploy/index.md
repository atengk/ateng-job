# 部署总览与拓扑选型

> **场景痛点**：不同规模团队对任务调度的运维边界差异极大——初创或中台业务希望零额外进程直连业务库快速投产，运维平台团队则希望通过独立容器或 Kubernetes 集中管理与观测；选错拓扑往往带来不必要的运维复杂度或改造返工。

AtengJob 依托 **RDBMS 唯一事实源**、**三正交角色开关**（`scheduler.enabled` / `worker.enabled` / `console.enabled`）与 **跨库 HTTP 长轮询传输接缝**，用同一套核心内核无缝覆盖「嵌入式 P2P 多活集群」「共享库独立控制面」与「零 DB 跨库分布式集群」三大生产形态。

## 三大生产部署拓扑对比

<DocDiagram
  src="/images/diagrams/deployment-topologies.svg"
  alt="嵌入式 P2P 多副本集群、共享库独立控制面与零 DB 跨库分布式集群三大拓扑对比"
  caption="图 1：三大生产部署拓扑——同一套业务 @AtengJob 代码平滑覆盖同库嵌入式、共享库控制面与零 DB 跨库云原生集群"
/>

## 场景选型速查矩阵

| 你的运行场景 | 推荐形态 | 角色开关组合 | 核心优势与边界 | 直达部署手册 |
| :--- | :--- | :--- | :--- | :--- |
| **业务微服务内嵌，零独立运维组件** | 嵌入式 P2P 多副本集群 | `scheduler=true`, `worker=true`, `console=true`（或仅网关节点开启） | 零额外进程、复用宿主事务（`TransactionalEnqueue`）与宿主 RBAC，多副本自动高可用与 Failover | [嵌入式多副本集群与 Failover →](./embedded-cluster.md) |
| **物理机 / 虚拟机独立部署控制面** | `ateng-job-server` Fat Jar | 默认 `scheduler=true`, `worker=false`, `console=true` | 单可执行 JAR + SHA-256 校验，`-Dloader.path=./drivers,./plugins` 外挂驱动与插件，五态轻鉴权（含 `ACCESS_TOKEN` 与复合模式） | [Fat Jar 与鉴权安全 →](./fat-jar-and-auth.md) |
| **测试环境或中小规模容器化集群** | Docker / Compose（单机或 Nginx 双副本） | 同上，前置 Nginx 关闭缓冲护航 SSE | 官方 GHCR + 阿里云 ACR 双架构镜像（`amd64`/`arm64`），一条命令拉起双活控制台与 SSE 代理 | [Docker 与 Compose 集群 →](./docker-compose.md) |
| **企业级云原生集群与高可用编排** | Kubernetes（Helm Chart / 原生 YAML） | 多副本 `Deployment` + `PDB` + 探针 | 非 root `10001`、只读根文件系统、Liveness/Readiness 探针、`ServiceMonitor`、全量 M2/M3 10 个内置插件按需配置与优雅排空 | [Kubernetes（Helm 与 YAML） →](./kubernetes.md) |
| **跨库零 DB 微服务分布式集群** | 2 副本 `ateng-job-server` + 零 DB Worker | 中心开 `/internal/worker/*` + Redis/Loki/S3 | 一条命令拉起双活中心 + Nginx + PG + Redis + Loki + MinIO + 多组零 DB 微服务，含切流与广播演练 | [跨库云原生分布式集群实战 →](./distributed-cluster.md) |
| **M3 动态切片、跨组工作流与全文检索集群** | `ateng-job-server` + 4 个零 DB 微服务 | 中心开 Redis + `CEL` + ClickHouse / ES 8 | 一条命令演练 8 片动态切片续跑、跨 3 组菱形 `WorkflowDag` 断点续跑与 ClickHouse/ES 跨执行全局检索 | [M3 编排与全局检索集群实战 →](./m3-orchestration.md) |

## 三正交角色开关组合参考

三个角色开关彼此完全解耦，可按节点职责自由裁剪：

```yaml
ateng:
  job:
    node-id: ${HOSTNAME:order-svc-1}
    worker-group: orders
    scheduler:
      enabled: true   # 负责周期定义扫描、过期租约回收与历史 Retention 清理
    worker:
      enabled: true   # 负责 Pull 认领任务并执行本地 @AtengJob / JobHandler
    console:
      enabled: true   # 负责挂载 /ateng-job 控制面 REST / SSE 与单 Jar 静态 SPA
```

- **全能嵌入式节点**：三开关全开，适合绝大多数中小型业务系统；
- **纯业务执行节点（Worker-Only）**：`scheduler=false, worker=true, console=false`，仅负责消费任务，配合独立的 `ateng-job-server`（共享同一数据库）实现控制面与计算面解耦；
- **独立调度观测壳（`ateng-job-server` 默认形态）**：`scheduler=true, worker=false, console=true`，统一托管控制台、周期扫描与过期租约巡检，并内置 `/internal/worker/*` 与全部 10 个 M2/M3 云原生与表达式插件（默认全关），按需以环境变量即可原位升维为跨库微服务调度与编排中心。

## 独立 `ateng-job-server` 如何接入业务执行端（Worker-Only）

> **场景痛点**：团队通过 Fat Jar、Docker Compose 或 Helm 单独拉起 `ateng-job-server` 后，最常问的问题是「业务微服务要不要配 `server-url` 向服务端注册？怎样让服务端控制台看到并触发业务代码里的 `@AtengJob`？」

::: tip 同库协作 vs 零 DB 跨库接入选型说明
- **共享数据库模式（同库嵌入式 Starter）**：若业务应用允许直连调度数据库，可引入 `ateng-job-spring-boot-starter` 作为纯执行 `WorkerNode`（`scheduler=false, worker=true, console=false`），无需配置 `server-url`，且保留同库 `TransactionalEnqueue` 原子入队能力；
- **零数据库跨库模式（`ateng-job-worker-spring-boot-starter`）**：若业务微服务按限界上下文独立建库、禁止直连调度库，可直接引入零 DB 客户端包 **`ateng-job-worker-spring-boot-starter`**（零 `DataSource`、零 `spring-jdbc`、零 Netty），通过单向出站 HTTP 长轮询对接多副本 `ateng-job-server`（支持 `HMAC_SHA256` 按 `WorkerGroup` 隔离与同接口远程 `HttpJobClient`），业务 `@AtengJob` 代码零改造平滑切换。完整配置与代码示例见 [全量配置参考（第 15 节）](../reference/configuration.md)。
:::

### 1. 业务服务引入 Starter（可选排除 `ateng-job-ui` 瘦身）

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.atengk</groupId>
      <artifactId>ateng-job-bom</artifactId>
      <version>1.0.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-spring-boot-starter</artifactId>
    <!-- 可选：纯 Worker 节点无需控制台静态资源时可剔除 ateng-job-ui -->
    <exclusions>
      <exclusion>
        <groupId>io.github.atengk</groupId>
        <artifactId>ateng-job-ui</artifactId>
      </exclusion>
    </exclusions>
  </dependency>
</dependencies>
```

### 2. 配置业务端共享同一数据库并启用纯 Worker 角色

```yaml
spring:
  datasource:
    # 指向与 ateng-job-server 相同的关系数据库（如业务本身有多数据源，请声明名为 atengJobDataSource 的专用 Bean 指向调度库）
    url: jdbc:postgresql://10.0.0.10:5432/ateng_job
    username: YOUR_DB_USER
    password: YOUR_DB_PASSWORD

ateng:
  job:
    node-id: ${HOSTNAME:order-worker-1}
    worker-group: orders            # 按微服务划分工作组，避免多服务混用 default
    schema:
      auto-migrate: false           # 由 DBA 预建表或由独立 ateng-job-server 统一维护表结构
    scheduler:
      enabled: false                # 关闭本地扫描，由独立 ateng-job-server 统一周期触发与租约巡检
    worker:
      enabled: true                 # 仅开启 Pull 执行器与租约心跳
      max-concurrency: 8
      shutdown-timeout: 20s
    console:
      enabled: false                # 关闭本地控制台，统一从独立 ateng-job-server 访问 UI
```

### 3. 编写 `@AtengJob` 并验证联动效果

业务侧只需像嵌入式模式一样在任意 Spring Bean 方法上声明 `@AtengJob(name = "order-reconcile", cron = "0 0/5 * * * *")`（详见 [`@AtengJob` 注解与任务模型](../guide/job-annotations.md)）。业务服务启动后即可在独立 `ateng-job-server` 控制台核验以下闭环形态：

1. **集群节点页**：出现 `nodeId = order-worker-1`、`workerGroup = orders`、角色为 `["WORKER"]` 的 `ONLINE` 节点，与独立服务端 `["SCHEDULER", "CONSOLE"]` 节点职责清晰分离；
2. **任务定义页**：自动出现 `order-reconcile` 及其 DTO JSON Schema 动态表单，且「处理器未注册」告警徽标消失；
3. **手动/定时触发与实时日志**：在独立控制台点击手动触发后，任务由 `order-worker-1` 自动 Pull 认领执行，业务 `ctx.log()` 经共享库实时回流至独立控制台 SSE 终端。

> 如业务系统自身拥有独立的业务数据库、只想把 12 张调度与工作流表放在 `ateng-job-server` 所在库，在业务应用中额外声明一个 `@Bean(name = "atengJobDataSource")` 指向调度库即可（详见 [场景模板 3：多数据源宿主](../reference/configuration.md#场景-3-多数据源宿主与独立-schema-隔离)）。

## 生产上线前统一核验清单

无论选择哪种形态，上线前均建议核验以下 5 项基础设施基线：

1. **数据库权限收敛**：生产关闭 `ateng.job.schema.auto-migrate: false`，使用 `scripts/export-ddl.sh` 导出目标方言全量或 `V002`/`V003`/`V004` 增量 SQL（独立服务端启用 `ACCESS_TOKEN` 或复合模式时追加 `--include-server-auth` 导出专属 `SERVER_AUTH_V001` 单表）交由 DBA 审批建表/升级，应用账号仅保留最小 DML 权限（详见 [多库方言、扩展与 DBA 运维](../guide/databases-and-dba.md)）；
2. **显式节点标识与工作组**：为每个副本注入稳定 `ateng.job.node-id` 与明确的 `ateng.job.worker-group`，防止不同业务服务混用默认组；
3. **鉴权与代理安全**：严禁在生产环境保持 `ATENG_JOB_SERVER_AUTH_MODE=NONE`；独立部署按场景选用 `TRUSTED_HEADER`（企业 SSO 网关 + 共享密钥）、`ACCESS_TOKEN`（无网关分级签发与多副本 0 秒吊销）、`TRUSTED_HEADER_OR_ACCESS_TOKEN`（网关嵌入与直连令牌复合模式）或纯无表高熵 `STATIC_TOKEN`，嵌入式部署严格配置宿主鉴权与 `frame-ancestors` 白名单；
4. **SSE 长连接代理调优**：经过 Nginx / Ingress / Envoy 时务必关闭响应缓冲（`proxy_buffering off`）并放宽读超时，避免实时日志卡顿或断链；
5. **优雅停机对齐**：确保 `ateng.job.worker.shutdown-timeout` 小于 Spring `timeout-per-shutdown-phase` 与 Kubernetes `terminationGracePeriodSeconds`，让在途任务优雅收口。
