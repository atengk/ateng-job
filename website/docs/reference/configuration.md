# 全量配置参考与场景模板

> **场景痛点**：刚接入时只需要 7 行最小配置，但一进入生产落地，团队立刻会面对「多副本集群怎么配优雅停机与租约」「多数据源宿主怎么指定调度库」「独立服务端有哪些环境变量」「跨库零 DB 微服务与 Redis/Loki/S3/MQ 插件怎么组合」「虚拟线程与双通道日志怎么开」「纯 Java 的 `JobEngineConfig` 参数怎么对应」等问题。本页先给出 **7 套复制即用的场景化完整模板**，再提供与源码逐字段一致的全量配置与环境变量速查表。

---

## 一、7 套典型场景完整配置模板（复制即用）

### 场景 1：本地开发与快速评估（H2 内存库 + 自动建表）

```yaml
spring:
  datasource:
    url: jdbc:h2:mem:ateng_job_dev;DB_CLOSE_DELAY=-1
    username: sa
    password: ""

ateng:
  job:
    worker-group: dev-local
    schema:
      auto-migrate: true
    scheduler:
      enabled: true
    worker:
      enabled: true
    console:
      enabled: true
      base-path: /ateng-job
    log:
      mirror-to-slf4j: true   # 业务 ctx.log() 同步打印到本地终端
```

### 场景 2：生产嵌入式多副本集群（推荐）

适用于多副本 Spring Boot 微服务直接内嵌调度、复用宿主 Spring Security 鉴权与业务数据库（关闭应用期自动建表，由 DBA 经 `scripts/export-ddl.sh` 预先建表）：

```yaml
server:
  shutdown: graceful
  forward-headers-strategy: framework

spring:
  lifecycle:
    timeout-per-shutdown-phase: 30s

ateng:
  job:
    node-id: ${HOSTNAME:order-svc-1}
    worker-group: orders
    storage:
      dialect: auto               # 已知 8 库自动识别；协议兼容库显式填 mysql / postgresql / oracle / ansi
    schema:
      auto-migrate: false         # 生产关闭自动 DDL，仅保留 12 张表最小 DML 权限
    scheduler:
      enabled: true
      scan-interval: 500ms
      batch-size: 100
      lease-sweep-interval: 15s
      worker-offline-threshold: 45s
    worker:
      enabled: true
      max-concurrency: 8
      lease-duration: 60s
      heartbeat-interval: 15s     # 建议 <= lease-duration / 3
      timeout-grace-period: 5s
      shutdown-timeout: 20s       # 须小于 spring.lifecycle.timeout-per-shutdown-phase
      fatal-exceptions:
        - java.lang.IllegalArgumentException
    console:
      enabled: true               # 仅希望由网关节点提供控制台时，普通业务副本可置 false
      base-path: /ateng-job
      frame-ancestors:
        - "'self'"
        - "https://portal.example.com"
      sse-max-active-streams: 100
      auth:
        spring-security:
          enabled: true
          worker-group-authority-prefix: "ateng-job:group:"
          authority-mappings:
            ROLE_JOB_ADMIN: ["*"]
            ROLE_JOB_OPS:
              - ateng-job:read
              - ateng-job:log:read
              - ateng-job:execution:trigger
              - ateng-job:execution:cancel
            ROLE_JOB_VIEWER:
              - ateng-job:read
    clock:
      db-synced: true
      refresh-interval: 1m
      max-jump-threshold: 5m
    retention:
      enabled: true
      interval: 1h
      execution-retention: 30d
      log-retention: 7d
      offline-node-retention: 1h
      definition-revision-max-count: 100
      workflow-run-retention: 30d
      workflow-revision-max-count: 100
    alert:
      log-enabled: true
    metrics:
      enabled: true
```

### 场景 3：多数据源宿主与独立 Schema 隔离

当业务系统存在多个 `DataSource`（如主交易库、报表只读库、调度专用库）时，声明名为 **`atengJobDataSource`** 的专用 Bean（优先级高于 `@Primary`）：

```java
@Configuration
public class AtengJobDataSourceConfig {

    @Bean(name = "atengJobDataSource")
    DataSource atengJobDataSource(@Qualifier("primaryDataSource") DataSource primaryDataSource) {
        // 如需使用 TransactionalEnqueue 与业务表同事务原子提交，须绑定到同一主业务数据源；
        // 如无需同事务入队，亦可指向独立的调度数据库 DataSource
        return primaryDataSource;
    }
}
```

配合 PostgreSQL 独立 Schema 连接串（表物理隔离在 `ateng_job` Schema，业务表在 `public`）：

```yaml
spring:
  datasource:
    url: jdbc:postgresql://db.internal:5432/orders?currentSchema=public,ateng_job
    username: YOUR_DB_USER
    password: YOUR_DB_PASSWORD
ateng:
  job:
    schema:
      auto-migrate: false
```

### 场景 4：独立 `ateng-job-server` + `ACCESS_TOKEN`（推荐）

适用于中小团队无前置认证网关独立部署控制面与周期扫描壳（`worker.enabled=false`，由同库业务微服务作为纯 Worker 消费任务），内置控制台「访问令牌」菜单免重启签发只读/受限工作组 `ajk_` 凭据与多副本 0 秒吊销（纯无表极简模式可将 `ATENG_JOB_SERVER_AUTH_MODE` 改为 `STATIC_TOKEN`）：

```bash
SERVER_PORT=8080 \
SPRING_DATASOURCE_URL="jdbc:postgresql://10.0.0.10:5432/ateng_job" \
SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
ATENG_JOB_NODE_ID="job-server-01" \
ATENG_JOB_STORAGE_DIALECT="auto" \
ATENG_JOB_SCHEMA_AUTO_MIGRATE="false" \
ATENG_JOB_SCHEDULER_ENABLED="true" \
ATENG_JOB_WORKER_ENABLED="false" \
ATENG_JOB_CONSOLE_ENABLED="true" \
ATENG_JOB_CONSOLE_BASE_PATH="/ateng-job" \
ATENG_JOB_CONSOLE_SSE_MAX_ACTIVE_STREAMS="100" \
ATENG_JOB_SERVER_AUTH_MODE="ACCESS_TOKEN" \
ATENG_JOB_SERVER_STATIC_TOKEN="YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-1.0.0.jar
```

#### 配套业务执行端（Worker-Only，共享同库接入）

业务微服务无需填写 `server-url`，只需引入 `ateng-job-spring-boot-starter`（可按需 `<exclusion>` 剔除 `ateng-job-ui`）、连接与上述 `ateng-job-server` **同一个关系数据库**（多数据源宿主可声明 `@Bean(name = "atengJobDataSource")` 指向调度库），并仅开启 `worker` 角色（详见 [部署总览：独立服务端接入业务执行端](../deploy/index.md#独立-ateng-job-server-如何接入业务执行端-worker-only)）：

```yaml
spring:
  datasource:
    url: jdbc:postgresql://10.0.0.10:5432/ateng_job
    username: YOUR_DB_USER
    password: YOUR_DB_PASSWORD

ateng:
  job:
    node-id: ${HOSTNAME:order-worker-1}
    worker-group: orders
    schema:
      auto-migrate: false
    scheduler:
      enabled: false
    worker:
      enabled: true
      max-concurrency: 8
      shutdown-timeout: 20s
    console:
      enabled: false
```

### 场景 5：独立 `ateng-job-server` + 企业 SSO 网关 `TRUSTED_HEADER` + 多租户

适用于前置 Nginx + OAuth2 Proxy / Envoy / APISIX 统一 SSO 登录的集团多租户部署（完整 Nginx 代理配置见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)）：

```bash
SERVER_ADDRESS="127.0.0.1" \
SERVER_PORT=8080 \
SPRING_DATASOURCE_URL="jdbc:postgresql://10.0.0.10:5432/ateng_job" \
SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
ATENG_JOB_SCHEMA_AUTO_MIGRATE="false" \
ATENG_JOB_CONSOLE_FRAME_ANCESTORS="'self',https://portal.example.com" \
ATENG_JOB_SERVER_AUTH_MODE="TRUSTED_HEADER" \
ATENG_JOB_SERVER_TRUSTED_USER_HEADER="X-Forwarded-User" \
ATENG_JOB_SERVER_TRUSTED_DISPLAY_NAME_HEADER="X-Forwarded-User-Name" \
ATENG_JOB_SERVER_TRUSTED_PERMISSIONS_HEADER="X-Forwarded-Permissions" \
ATENG_JOB_SERVER_TRUSTED_WORKER_GROUPS_HEADER="X-Forwarded-Worker-Groups" \
ATENG_JOB_SERVER_TRUSTED_TENANT_HEADER="X-Forwarded-Tenant" \
ATENG_JOB_SERVER_TRUSTED_SECRET_HEADER="X-Ateng-Job-Proxy-Secret" \
ATENG_JOB_SERVER_TRUSTED_SECRET="YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS" \
ATENG_JOB_SERVER_MULTI_TENANT_ENABLED="true" \
ATENG_JOB_SERVER_MULTI_TENANT_AVAILABLE_TENANTS="default,tenant-alpha,tenant-beta,global" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-1.0.0.jar
```

### 场景 6：高并发虚拟线程与全链路可观测调优（JDK 21 / 25）

适用于大量外部 HTTP/RPC I/O 密集任务、需要 PostgreSQL 原生跨节点唤醒与自动捕获深层业务 Service 日志的高吞吐场景：

```yaml
ateng:
  job:
    virtual-threads: true           # JDK 21/25 开启虚拟线程执行器（全链路 ReentrantLock + Semaphore 无 Pinning）
    worker:
      max-concurrency: 64           # 结合数据库最大连接池合理设定并发背压上限
      claim-batch-size: 32
      poll-min-backoff: 100ms
      poll-max-backoff: 1s
    wakeup:
      postgres-listen-enabled: true # 仅 PostgreSQL 直连/Session 池生效；PgBouncer 事务池自动无感降级
      postgres-channel: ateng_job_wakeup
    log:
      mirror-to-slf4j: false        # 高吞吐下可关闭镜像减少容器 stdout 冗余
      mdc-bridge-enabled: true      # 自动捕获业务 Service 内普通 SLF4J 日志至控制台 SSE 终端
      batch-size: 200
      flush-interval: 200ms
      max-lines-per-execution: 50000
    metrics:
      enabled: true                 # 配合 /actuator/prometheus 暴露 9 项 ateng.job.* 指标
```

### 场景 7：跨库云原生分布式集群 + 云原生插件组合（独立中心 + 零 DB 微服务）

适用于微服务按业务域独立建库、禁止直连调度库，且需要 Redis 毫秒级无状态唤醒、Grafana Loki（或 MinIO/S3）外置日志、旁路事件广播与 `HttpJob` 出口隔离的中大型集群（一键 Docker 复现见 [跨库云原生分布式集群实战](../deploy/distributed-cluster.md)）：

```bash
# 调度中心（ateng-job-server 原位内置全部 10 个 M2/M3 官方插件，按环境变量零重打包激活）
SERVER_PORT=8080 \
SPRING_DATASOURCE_URL="jdbc:postgresql://10.0.0.10:5432/ateng_job" \
SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
ATENG_JOB_SCHEMA_AUTO_MIGRATE="false" \
ATENG_JOB_VIRTUAL_THREADS="true" \
ATENG_JOB_SERVER_AUTH_MODE="ACCESS_TOKEN" \
ATENG_JOB_SERVER_STATIC_TOKEN="YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED="true" \
ATENG_JOB_SERVER_WORKER_AUTH_MODE="HMAC_SHA256" \
ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_ORDERS="YOUR_ORDERS_HMAC_SECRET_32" \
ATENG_JOB_WAKEUP_REDIS_ENABLED="true" \
ATENG_JOB_WAKEUP_REDIS_URI="redis://10.0.0.20:6379/0" \
ATENG_JOB_LOG_LOKI_ENABLED="true" \
ATENG_JOB_LOG_LOKI_ENDPOINT="http://10.0.0.30:3100" \
ATENG_JOB_EVENT_WEBHOOK_ENABLED="true" \
ATENG_JOB_EVENT_WEBHOOK_URL="https://hooks.example.com/ateng-job" \
ATENG_JOB_EVENT_WEBHOOK_SIGNING_SECRET="YOUR_WEBHOOK_HMAC_SECRET_32" \
ATENG_JOB_HTTP_JOB_ENABLED="true" \
ATENG_JOB_HTTP_JOB_WORKER_GROUP="http-egress" \
ATENG_JOB_HTTP_JOB_SSRF_ALLOW_HOSTS="*.svc.cluster.local" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-1.0.0.jar
```

```yaml
# 配套零 DB 业务微服务（仅引入 ateng-job-worker-spring-boot-starter，零 DataSource / 零入站端口）
ateng:
  job:
    node-id: ${HOSTNAME:worker-orders-1}
    worker-group: orders
    virtual-threads: true
    remote:
      server-urls: https://jobs.internal:8080
      long-poll-wait: 20s
      auth:
        mode: HMAC_SHA256
        hmac:
          secret: ${ATENG_JOB_WORKER_HMAC_ORDERS:YOUR_ORDERS_HMAC_SECRET_32}
          fixed-worker-group: orders
    worker:
      enabled: true
      max-concurrency: 8
    log:
      mdc-bridge-enabled: true
```

---

## 二、全量属性参考（与源码逐字段对齐）

### 1. 通用、存储方言与角色开关（`ateng.job.*`）

三正交角色开关互不隐式耦合，可任意组合为全能嵌入式节点、纯执行节点（Worker）、纯调度节点或纯控制台节点（专题详见 [部署总览与拓扑选型](../deploy/index.md)）。

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.enabled` | `true` | 总开关；设为 `false` 彻底关闭自动装配（直接短路并跳过 `ateng.job.mode` 校验） |
| `ateng.job.mode` | `auto` | 自动装配运行模式（环境变量 `ATENG_JOB_MODE`，大小写不敏感，留空等价于 `auto`）：`auto`（有 `DataSource` 时装配嵌入式，无 `DataSource` 时嵌入式 7 类零残留退让由远程 Worker 接管）、`embedded`（显式锁定嵌入式，强制远程 Worker 退让；缺嵌入式 Starter 或缺 `DataSource` 启动快速失败）、`remote`（显式锁定远程执行器，即使容器存在 `DataSource` 与 WebMVC 也强制嵌入式 7 类及全部 10 个官方扩展插件整体退让；缺 Worker Starter 或独立 `ateng-job-server` 误配时启动快速失败）。非法取值启动期立即快速失败 |
| `ateng.job.node-id` | 自动防撞派生（见说明） | 当前节点唯一标识；显式配置始终优先（K8s 建议注入 Pod 名）。未配置时，Spring Web 固定端口自动派生 `<workerGroup>@<host>:<port>`（重启稳定不产生僵尸离线节点），非 Web 或 `server.port=0` 随机端口回落 `<workerGroup>@<host>-<8位短随机>` |
| `ateng.job.worker-group` | `default` | 节点默认归属 `WorkerGroup`；`@AtengJob` 未显式指定 `workerGroup` 时自动继承该值 |
| `ateng.job.virtual-threads` | `false`（读取 `-Dateng.job.virtual-threads`） | JDK 21+ 环境下启用虚拟线程执行器 |
| `ateng.job.storage.dialect` | `auto` | 数据库方言：`auto`（自动识别，未知库快速失败）、8 套内置名（`postgresql`/`mysql`/`mariadb`/`dm8`/`kingbase`/`oracle`/`h2`/`sqlite`）、`ansi` 或外部 `SqlDialectProvider` SPI 方言名 |
| `ateng.job.storage.dialect-detect-timeout` | `0s`（嵌入式默认快速失败；`ateng-job-server` 默认 `30s`） | `dialect=auto` 启动探测方言时，遇到数据库冷启动/尚未就绪等瞬时连接异常的最大重试总超时；`0s` 表示不重试立即失败（不支持的未知数据库始终立即快速失败，不参与重试） |
| `ateng.job.storage.dialect-detect-retry-interval` | `500ms` | 方言探测瞬时连接失败后的初始重试退避间隔（按指数退避逐步增长至单次上限 `3s`，直至到达 `dialect-detect-timeout`） |
| `ateng.job.schema.auto-migrate` | `true` | 启动期自动幂等建表；生产无 DDL 权限时设为 `false` 并配合 `scripts/export-ddl.sh` |

### 2. 调度器与执行器（`scheduler.*` / `worker.*`）

详见专题 [并发控制、重试超时与自愈](../guide/resilience-and-concurrency.md)。

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.scheduler.enabled` | `true` | 是否开启周期触发扫描、租约过期巡检与 Retention 清理 |
| `ateng.job.scheduler.scan-interval` | `500ms` | 周期定义扫描间隔 |
| `ateng.job.scheduler.batch-size` | `100` | 单轮扫描推进的最大定义数 |
| `ateng.job.scheduler.lease-sweep-interval` | `15s` | 过期租约回收与 `running_count` 自愈巡检间隔 |
| `ateng.job.scheduler.lease-sweep-batch-size` | `100` | 单次巡检回收的最大条数 |
| `ateng.job.scheduler.worker-offline-threshold` | `45s` | `WorkerNode` 心跳超时判定为 `OFFLINE` 的阈值 |
| `ateng.job.worker.enabled` | `true` | 是否开启 Pull 任务认领与执行循环 |
| `ateng.job.worker.max-concurrency` | `max(2, CPU*2)` | 本节点 `Semaphore` 并发槽位上限 |
| `ateng.job.worker.claim-batch-size` | `0`（自动） | 单轮批量认领数量，`0` 时由内核按空闲槽位自适应计算 |
| `ateng.job.worker.lease-duration` | `60s` | `ExecutionLease` 单次租约有效期 |
| `ateng.job.worker.heartbeat-interval` | `15s` | 租约续期与协作取消信号拉取间隔（建议 ≤ `lease-duration / 3`） |
| `ateng.job.worker.timeout-grace-period` | `5s` | 硬超时中断后的宽限等待时长，耗尽后强制终态 `FAILED (TIMEOUT)` |
| `ateng.job.worker.poll-min-backoff` | `200ms` | 空闲退避轮询最小间隔 |
| `ateng.job.worker.poll-max-backoff` | `2s` | 空闲退避轮询最大间隔 |
| `ateng.job.worker.shutdown-timeout` | `10s` | 优雅停机等待在途任务排空超时 |
| `ateng.job.worker.remove-node-on-graceful-shutdown` | `false` | 优雅停机时是否直接物理移除当前 `WorkerNode` 记录；默认 `false` 保留短期离线观测（标记 `GRACEFUL_SHUTDOWN`）以便排障，高频滚动发布场景可按需置 `true` |
| `ateng.job.worker.max-output-bytes` | `65536`（64 KiB） | 单次执行结构化输出 `output_json` 的 UTF-8 字节硬上限；超限或非法 JSON 拒绝写入并收口为 `FAILED` |
| `ateng.job.worker.fatal-exceptions` | `[]` | 命中列表的异常类直接短路进入终态 `FAILED`，跳过重试 |
| `ateng.job.sharding.max-shards` | `10000` | 单次 `DynamicSharding` `SHARD_MAP` 阶段允许拆出的最大分片总数硬上限；超限拒绝落盘任何分片并以 `SHARD_LIMIT_EXCEEDED` 不可重试失败 |
| `ateng.job.sharding.max-shard-payload-bytes` | `16384`（16 KiB） | 单个 `SHARD_TASK` 分片入参 JSON 的 UTF-8 字节硬上限；任一片超限即全批拦截，0 脏片落盘 |
| `ateng.job.sharding.dispatch-batch-size` | `500` | `SHARD_MAP` 向存储层分批幂等提交子分片时的单批条数（按 `(parent_execution_id, shard_index)` 唯一去重） |
| `ateng.job.sharding.reduce-page-size` | `200` | `SHARD_REDUCE` 阶段游标流式拉取子分片结果时的默认每页条数（上限 `1000`） |

### 3. 控制台、SSE 容量与权限软桥接（`console.*`）

详见专题 [可视化控制台使用指南](../guide/console-guide.md) · [宿主权限、独立鉴权与多租户](../guide/host-integration.md)。

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.console.enabled` | `true` | 是否挂载控制面 REST/SSE 与单 Jar 静态 SPA |
| `ateng.job.console.base-path` | `/ateng-job` | 控制台挂载子路径（推荐不带尾斜杠） |
| `ateng.job.console.tenant-header` | `X-Tenant-Id` | 控制面 REST / SSE 读取并透出至 `<meta name="ateng-job-tenant-header">` 与运行时 OpenAPI 的租户覆盖请求头名（如 `X-Ateng-Job-Tenant`） |
| `ateng.job.console.openapi-enabled` | `true` | 是否暴露 `/api/v1/openapi.json` |
| `ateng.job.console.frame-ancestors` | `["'self'"]` | `CSP frame-ancestors` 嵌入白名单，严禁 `*` 或 `null` |
| `ateng.job.console.sse-heartbeat-interval` | `15s` | SSE 保活心跳间隔，防网关闲置断开 |
| `ateng.job.console.sse-stream-timeout` | `0s` | `0s` 表示不设强杀超时，由终态或断连收口 |
| `ateng.job.console.sse-max-active-streams` | `100` | 单节点最大同时活跃 SSE 实时日志流连接数（`0` 表示不限制；超限返回 `503 SSE_CAPACITY_EXCEEDED`） |
| `ateng.job.console.auth.spring-security.enabled` | `false` | 启用零代码 Spring Security `GrantedAuthority` 软桥接 |
| `ateng.job.console.auth.spring-security.authority-prefix` | `""` | 匹配权限前的统一前缀 |
| `ateng.job.console.auth.spring-security.worker-group-authority-prefix` | `ateng-job:group:` | 解析 `allowedWorkerGroups` 数据域的前缀 |
| `ateng.job.console.auth.spring-security.allow-anonymous` | `false` | 是否允许未认证访问（默认严禁） |
| `ateng.job.console.auth.spring-security.authority-mappings` | `{}` | 角色到 6 项权限原子的映射表（`*` 表示全部权限） |

### 4. 时钟、唤醒、日志、告警、清理与指标

详见专题 [可观测性、双通道日志与告警 SPI](../guide/observability-and-alerts.md) · [多库方言、扩展与 DBA 运维](../guide/databases-and-dba.md)。

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.clock.db-synced` | `true` | 是否启用 `DatabaseSyncedClock` 校准多节点时钟偏移 |
| `ateng.job.clock.refresh-interval` | `1m` | 数据库时间校准周期 |
| `ateng.job.clock.max-jump-threshold` | `5m` | 异常时间跳变保护阈值（连续 3 次同窗口确认） |
| `ateng.job.wakeup.postgres-listen-enabled` | `false` | 是否启用 PostgreSQL 原生 `LISTEN/NOTIFY` 跨节点唤醒 |
| `ateng.job.wakeup.postgres-channel` | `ateng_job_wakeup` | PostgreSQL 通知频道名称（强制全小写 `^[a-z_][a-z0-9_]{0,62}$`） |
| `ateng.job.wakeup.redis.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-wakeup-redis` 的 Redis 无状态 Pub/Sub 唤醒配置（详见下文第 10 节） |
| `ateng.job.log.batch-size` | `100` | 结构化日志攒批刷盘行数阈值 |
| `ateng.job.log.flush-interval` | `250ms` | 结构化日志攒批刷盘时间阈值 |
| `ateng.job.log.max-lines-per-execution` | `50000` | 单次执行日志软上限（超限自动写入唯一 `SYSTEM` 截断提示） |
| `ateng.job.log.tail-poll-interval` | `500ms` | SSE 实时日志尾随数据库轮询间隔 |
| `ateng.job.log.mirror-to-slf4j` | `true` | 是否将 `ctx.log()` 同步镜像输出至宿主 SLF4J 控制台（自动规避 MDC 回环） |
| `ateng.job.log.mdc-bridge-enabled` | `false` | 是否开启 Logback MDC 自动捕获业务 Service SLF4J 日志（零 `synchronized` 防回环） |
| `ateng.job.log.loki.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-log-loki` 的 Grafana Loki 3.0+ 纯 JDK 零 SDK 外置日志存储配置（详见下文第 11 节） |
| `ateng.job.log.s3.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-log-s3` 的 S3 / MinIO 纯 JDK SigV4 热缓冷归与兜底补归配置（详见下文第 12 节） |
| `ateng.job.log.es.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-log-es` 的 Elasticsearch 8/9 与 OpenSearch 2/3 纯 JDK 日志与全文检索配置（详见下文第 19 节） |
| `ateng.job.log.clickhouse.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-log-clickhouse` 的 ClickHouse 纯 JDK 列存日志与跨执行检索配置（详见下文第 20 节） |
| `ateng.job.alert.log-enabled` | `true` | 是否启用默认 SLF4J 告警/恢复事件日志留痕（可与自定义 `ExecutionEventSink` 并存） |
| `ateng.job.event.webhook.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-event-webhook` 的纯 JDK 防 SSRF Webhook 旁路事件推送配置（详见下文第 13 节） |
| `ateng.job.event.kafka.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-event-kafka` 的 Apache Kafka 旁路事件发布配置（详见下文第 14 节） |
| `ateng.job.event.rabbitmq.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-event-rabbitmq` 的 RabbitMQ 旁路事件发布配置（详见下文第 16 节） |
| `ateng.job.event.rocketmq.*` | `enabled=false` | 可选独立插件 `ateng-job-plugin-event-rocketmq` 的 Apache RocketMQ 5.x Proxy 旁路事件发布配置（详见下文第 17 节） |
| `ateng.job.retention.enabled` | `true` | 是否在 `scheduler.enabled=true` 节点自动清理历史数据 |
| `ateng.job.retention.interval` | `1h` | 清理调度周期 |
| `ateng.job.retention.execution-retention` | `30d` | 终态执行记录保留时长 |
| `ateng.job.retention.log-retention` | `7d` | 终态执行日志保留时长（跳过活跃任务旧日志） |
| `ateng.job.retention.offline-node-retention` | `1h` | `OFFLINE` 节点记录保留时长（引擎启动后 1 分钟即触发首次清扫，此后按 `interval` 周期执行） |
| `ateng.job.retention.definition-revision-max-count` | `100` | 单个 `JobDefinition` 保留的最新 `DefinitionRevision` 审计修订条数上限 |
| `ateng.job.retention.workflow-run-retention` | `30d` | 终态 `WorkflowRun` 及关联 `WorkflowNodeRun` 保留时长（跳过 `PENDING`/`RUNNING` 活跃运行实例） |
| `ateng.job.retention.workflow-revision-max-count` | `100` | 单个 `WorkflowDefinition` 保留的最新 `WorkflowRevision` 审计修订条数上限 |
| `ateng.job.retention.batch-size` | `500` | 单批删除上限 |
| `ateng.job.retention.batch-pause` | `100ms` | 批间休眠间隔 |
| `ateng.job.metrics.enabled` | `true` | 类路径含 Micrometer 时自动注册 9 项 `ateng.job.*` 指标 |

### 5. `@AtengJob` 与 `JobDefinition` 默认策略及列宽护栏

全链路（注解扫描、Java `JobClient`、控制面 REST API 与前端表单）共享统一默认值（`JobDefinitionDefaults`）与物理表列宽护栏（`JobInputValidator`）：

| 策略 / 字段 | 统一默认值 / 长度上限 | 工程语义说明 |
| :--- | :--- | :--- |
| `workerGroup`（`@AtengJob` 留空时） | 继承 `ateng.job.worker-group`（默认 `default`） | 避免微服务内每个任务注解重复填写工作组名 |
| `overlappingPolicy` | `SKIP` | 默认防慢任务重入，跳过仅冷表记录 `DISCARDED` 不触发告警 |
| `misfirePolicy` / `misfireThresholdMs` | `IGNORE` / `60000`（60s） | 默认防重启瞬间补偿风暴，按业务幂等按需切 `FIRE_ONCE` |
| `maxRetries` / `retryBackoffMs` | `0` / `5000`（5s） | 默认保护非幂等任务；开启重试时采用 5s 基准指数退避（±20% 抖动，上限 1h） |
| `failoverMaxRetries` | `1` | 节点宕机租约过期允许自动回收重派 1 次（严格至多一次可置 `0`） |
| `alertFailureThreshold` / `alertCooldownMs` | `1` / `300000`（5m） | 连续失败达阈值触发告警，冷却期内精准抑制并累计抑制次数 |
| `shardMaxConcurrency` | `0`（不限） | `ExecutionMode.SHARDING` 下单个 `JobDefinition` 允许集群并发运行的 `SHARD_TASK` 硬上限（`0` 表示不限；同时内置同工作组普通 `CLUSTER` 任务零饥饿保护） |
| `shardFailFast` | `false` | `SHARDING` 分片失败策略：`false` 默认跑完其余分片再统一收口并仅发 1 次父级告警；`true` 任一片最终失败时批量取消剩余 `PENDING` 分片（`SHARD_FAIL_FAST`）并向运行中分片下发协作取消 |
| `shardReduceOnPartialFailure` | `false` | `SHARDING` 部分分片失败时是否仍进入 `SHARD_REDUCE`：`false` 仅在 100% 分片 `SUCCEEDED` 时运行 Reduce；`true` 在部分失败后仍触发 Reduce（聚合结果输出保留于父执行 `output_json`，父终态仍为 `FAILED`） |
| 标识符物理列宽上限 | `id ≤ 36`、`tenantId ≤ 64`、`workerGroup ≤ 64`、`definitionKey ≤ 128`、`handlerName ≤ 128`、`calendarKey ≤ 128`、`updatedBy/triggeredBy/traceParent ≤ 128`、`reason ≤ 512` | 写库前统一拦截，避免不同数据库截断行为不一致 |
| 文本与 JSON 载荷上限 | `displayName ≤ 255`、`bizKey ≤ 255`、`description ≤ 1024`、入参 JSON 载荷 `≤ 1048576`（1 MiB 字符）、受控输出 `output_json ≤ 65536`（默认 64 KiB UTF-8 字节，可通过 `max-output-bytes` 调整） | 入参超限抛出 `JobValidationException`（HTTP `400 INVALID_ARGUMENT`）；输出超限或非法 JSON 在 Worker 侧与中心/存储侧双向拒绝写入，直接收口为不可重试 `FAILED`（`OUTPUT_LIMIT_EXCEEDED` / `INVALID_OUTPUT_JSON`） |

#### 受控结构化输出（`output_json`）最小用法与预期形态

> **场景痛点**：动态切片汇总与工作流下游条件路由需要消费上游任务返回的结构化结果，但直接把业务大报文或无界 JSON 塞进数据库会引发冷表膨胀与截断坏数据。`JobResult.okWithOutput(...)` / `JobResult.ok(summary, output)` 在 Worker 侧与服务端/存储侧双向校验合法 JSON 与 UTF-8 字节上限（默认 64 KiB），只传递控制面元数据与摘要，拒绝截断写入。

```yaml
ateng:
  job:
    worker:
      max-output-bytes: 65536 # 可按需调整单次执行 output_json 的 UTF-8 字节上限
```

```java
@AtengJob(name = "daily-export", displayName = "每日账单导出")
public JobResult execute(JobContext ctx) {
    // 返回摘要与受控 JSON 对象（对象体建议仅放游标、条数、文件路径等小体积元数据）
    String outputJson = "{\"rows\":1280,\"fileKey\":\"s3://exports/2026-12-30.parquet\"}";
    return JobResult.ok("导出 1280 行完成", outputJson);
}
```

- **正常落库与接口形态**：`ateng_job_execution.output_json` 原样保存规范化后的 JSON 字符串，控制面 `GET /api/v1/executions/{id}` 返回同值 `outputJson` 字段；未显式输出时保持 `null`，零额外存储开销。
- **超限或非法 JSON 拦截**：当 UTF-8 字节数超过 `max-output-bytes` 或内容无法解析为合法 JSON 时，不写入任何残缺内容（`output_json` 保持 `null`），执行直接进入终态 `FAILED` 且不触发重试，错误码明确记录为 `OUTPUT_LIMIT_EXCEEDED` 或 `INVALID_OUTPUT_JSON`（跨库 `/internal/worker/complete` 同步返回 HTTP `400` 同名错误码）。

#### 动态切片（`DynamicSharding` / `ShardingJobHandler`）最小用法与预期形态

> **场景痛点**：账单批处理、全量对账或数据迁移常需按当日数据量动态拆分为数百乃至数千分片并行执行，并在收尾汇总结果；传统静态取模难以应对数据倾斜，而引入分布式计算框架或在执行器内嵌 H2 又过于沉重。实现 **`ShardingJobHandler<P, S>`**（或无入参简化版 **`SimpleShardingJobHandler<S>`**）即可在纯关系库三阶段 Pull 引擎（`SHARD_MAP` → N × `SHARD_TASK` → 可选 `SHARD_REDUCE`）上零额外中间件完成动态拆片、并发限流与游标流式汇总。

```yaml
ateng:
  job:
    sharding:
      max-shards: 10000             # 单次 MAP 最大分片数硬护栏
      max-shard-payload-bytes: 16384 # 单片入参 UTF-8 字节硬上限（16 KiB）
      dispatch-batch-size: 500      # 分批幂等落盘批大小
      reduce-page-size: 200         # REDUCE 游标流式翻页大小（上限 1000）
```

```java
@Component
public class DailyBillShardingHandler extends SimpleShardingJobHandler<DailyBillShardingHandler.BillRange> {

    public record BillRange(long fromId, long toId) {}

    @Override
    public String name() {
        return "daily-bill-sharding";
    }

    @Override
    public Class<BillRange> shardType() {
        return BillRange.class;
    }

    @Override
    public int shardMaxConcurrency() {
        return 16; // 限制该定义集群并发 SHARD_TASK 上限，防止挤占同工作组普通 CLUSTER 任务
    }

    @Override
    public boolean reduceEnabled() {
        return true;
    }

    @Override
    protected List<BillRange> map(JobContext ctx) {
        // 动态拆片：0 片也是合法空作业（开启 reduce 时仍执行 1 次空流 Reduce，否则父实例直接 SUCCEEDED）
        return List.of(new BillRange(1, 1000), new BillRange(1001, 2000));
    }

    @Override
    public JobResult process(ShardTaskContext<BillRange> ctx) {
        BillRange range = ctx.shard();
        long count = range.toId() - range.fromId() + 1;
        return JobResult.ok("range=" + range.fromId() + ".." + range.toId(), "{\"processed\":" + count + "}");
    }

    @Override
    public JobResult reduce(ShardReduceContext ctx) {
        long[] total = {0L};
        // 游标分页流式读取全部子分片结果，恒定内存占用；中小作业亦可直接调用 ctx.collectAll()
        ctx.forEachShard(item -> {
            if (item.status() == JobExecutionStatus.SUCCEEDED && item.outputJson() != null) {
                total[0] += parseProcessed(item.outputJson());
            }
        });
        return JobResult.ok("total=" + total[0], "{\"totalProcessed\":" + total[0] + "}");
    }
}
```

- **预期运行态与落库形态**：
  - 触发后在热表与冷表生成 1 条 `execution_kind = 'SHARD_PARENT'` 父汇总实例（独占 `OverlappingPolicy`、活跃 `bizKey` 与 1 份定义级 `running_count` 槽位，Worker 永不认领父行）及 1 条 `SHARD_MAP` 子实例；
  - 任一目标工作组 Worker 拉取 `SHARD_MAP` 完成分片拆分后，先全量校验片数与单片字节上限（超限立即不可重试失败 `SHARD_LIMIT_EXCEEDED` 且 0 分片落盘），再分批按 `(parent_execution_id, shard_index)` 幂等写入 `N` 条 `SHARD_TASK` 后才结算 `SHARD_MAP = SUCCEEDED`；
  - 集群多 Worker 在 `shardMaxConcurrency` 公平配额与防饥饿两趟认领下并行消费 `SHARD_TASK`；全片终态后按失败策略自动触发或跳过 `SHARD_REDUCE`（其 `output_json` 同步回填至父执行 `output_json`），父执行最终原子收口并释放 `running_count` 且至多发出 1 次父级防风暴告警（绝不产生分片级告警风暴）。

### 6. 独立服务端 `ateng-job-server` 完整环境变量映射表

独立服务端 `ateng-job-server` 在 `application.yml` 中预置了全量核心与 **10 个 M2/M3 内置插件** 环境变量绑定（默认 `worker.enabled=false`、`http-job.enabled=false`、`worker-transport.enabled=false` 以及 Redis / Loki / S3 / ES / ClickHouse / 四类旁路事件 / `cel-java` 沙箱插件全部默认 `false`，`worker.max-concurrency=8`、`worker.shutdown-timeout=20s`、`timeout-per-shutdown-phase=30s`），下表一并列出高频 Relaxed Binding 项 `ATENG_JOB_SERVER_AUTH_TRUSTED_HEADER_DEFAULT_PERMISSIONS` 与按工作组隔离 HMAC 密钥前缀：

| 环境变量 | 映射配置项 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `SERVER_PORT` | `server.port` | `8080` | HTTP 监听端口 |
| `ATENG_JOB_SHUTDOWN_PHASE_TIMEOUT` | `spring.lifecycle.timeout-per-shutdown-phase` | `30s` | Spring 优雅停机阶段超时 |
| `SPRING_DATASOURCE_URL` | `spring.datasource.url` | `jdbc:h2:mem:ateng_job_server;DB_CLOSE_DELAY=-1` | JDBC 连接串（生产须换外置 RDBMS） |
| `SPRING_DATASOURCE_USERNAME` | `spring.datasource.username` | `sa` | 数据库用户名 |
| `SPRING_DATASOURCE_PASSWORD` | `spring.datasource.password` | `""` | 数据库密码 |
| `ATENG_JOB_NODE_ID` | `ateng.job.node-id` | 自动防撞派生 | 节点唯一标识（K8s 建议注入 Pod 名；未配置时 Web 固定端口自动派生 `<workerGroup>@<host>:<port>`） |
| `ATENG_JOB_WORKER_GROUP` | `ateng.job.worker-group` | `default` | 节点默认工作组 |
| `ATENG_JOB_VIRTUAL_THREADS` | `ateng.job.virtual-threads` | `false` | JDK 21+ 启用虚拟线程执行器 |
| `ATENG_JOB_STORAGE_DIALECT` | `ateng.job.storage.dialect` | `auto` | 数据库方言（`auto` / 8 套内置名 / `ansi` / 自定义 SPI 名） |
| `ATENG_JOB_STORAGE_DIALECT_DETECT_TIMEOUT` | `ateng.job.storage.dialect-detect-timeout` | `30s` | 启动期自动探测方言遇数据库冷启动瞬时连接失败的最大重试总超时（设 `0s` 关闭重试） |
| `ATENG_JOB_STORAGE_DIALECT_DETECT_RETRY_INTERVAL` | `ateng.job.storage.dialect-detect-retry-interval` | `500ms` | 方言探测瞬时连接失败后的初始指数退避间隔（单次退避封顶 `3s`） |
| `ATENG_JOB_SCHEMA_AUTO_MIGRATE` | `ateng.job.schema.auto-migrate` | `true` | 是否自动幂等建表 |
| `ATENG_JOB_ALERT_LOG_ENABLED` | `ateng.job.alert.log-enabled` | `true` | 告警/恢复事件默认日志留痕 |
| `ATENG_JOB_HTTP_JOB_ENABLED` | `ateng.job.http-job.enabled` | `false` | 内置零代码 `HttpJob`（`ateng.http`）开关（最小权限默认关闭） |
| `ATENG_JOB_HTTP_JOB_WORKER_GROUP` | `ateng.job.http-job.worker-group` | `""` | `ateng.http` 独立出口 `WorkerGroup`（留空继承 `ateng.job.worker-group`） |
| `ATENG_JOB_HTTP_JOB_CONNECT_TIMEOUT` | `ateng.job.http-job.connect-timeout` | `5s` | 默认 HTTP 建连超时 |
| `ATENG_JOB_HTTP_JOB_READ_TIMEOUT` | `ateng.job.http-job.read-timeout` | `30s` | 默认单次 HTTP 请求读超时 |
| `ATENG_JOB_HTTP_JOB_MAX_REDIRECTS` | `ateng.job.http-job.max-redirects` | `5` | 最大重定向跳数上限（每跳强制经 SSRF 护栏校验） |
| `ATENG_JOB_HTTP_JOB_MAX_RESPONSE_BODY_BYTES` | `ateng.job.http-job.max-response-body-bytes` | `1048576` | 单次响应体最大读取字节数（默认 1 MiB） |
| `ATENG_JOB_HTTP_JOB_LOG_BODY_PREVIEW_CHARS` | `ateng.job.http-job.log-body-preview-chars` | `512` | 执行日志中输出的响应体预览字符上限（`0` 表示关闭） |
| `ATENG_JOB_HTTP_JOB_SSRF_ALLOW_CIDRS` | `ateng.job.http-job.ssrf.allow-cidrs` | `[]` | 显式放行的受信任内网 CIDR 白名单（逗号分隔） |
| `ATENG_JOB_HTTP_JOB_SSRF_ALLOW_HOSTS` | `ateng.job.http-job.ssrf.allow-hosts` | `[]` | 显式放行的受信任主机名白名单（支持精确名与 `*.domain`，禁止纯 `*`） |
| `ATENG_JOB_HTTP_JOB_SSRF_BLOCK_CLOUD_METADATA` | `ateng.job.http-job.ssrf.block-cloud-metadata` | `true` | 云厂商元数据地址硬阻断（开启时优先级高于宽泛白名单） |
| `ATENG_JOB_HTTP_JOB_ENV_ALLOWED_PREFIXES` | `ateng.job.http-job.env.allowed-prefixes` | `["ATENG_JOB_HTTP_SECRET_"]` | 允许 `${ENV_VAR}` 占位符解析的环境变量前缀白名单（大小写敏感，逗号分隔；显式置空禁用全部占位符，严禁 `*`；未命中返回不可重试 `HTTP_ENV_VAR_NOT_ALLOWED`） |
| `ATENG_JOB_SCHEDULER_ENABLED` | `ateng.job.scheduler.enabled` | `true` | 周期调度与过期租约巡检开关 |
| `ATENG_JOB_WORKER_ENABLED` | `ateng.job.worker.enabled` | `false` | 独立服务端本地执行开关（默认关闭） |
| `ATENG_JOB_WORKER_MAX_CONCURRENCY` | `ateng.job.worker.max-concurrency` | `8` | 启用本地执行时的并发槽位上限 |
| `ATENG_JOB_WORKER_SHUTDOWN_TIMEOUT` | `ateng.job.worker.shutdown-timeout` | `20s` | 停机等待在途任务排空超时 |
| `ATENG_JOB_WORKER_REMOVE_NODE_ON_GRACEFUL_SHUTDOWN` | `ateng.job.worker.remove-node-on-graceful-shutdown` | `false` | 优雅停机时是否直接物理移除 `WorkerNode` 记录 |
| `ATENG_JOB_RETENTION_OFFLINE_NODE` | `ateng.job.retention.offline-node-retention` | `1h` | `OFFLINE` 节点记录保留时长 |
| `ATENG_JOB_WORKER_MAX_OUTPUT_BYTES` | `ateng.job.worker.max-output-bytes` | `65536` | 本地执行与存储层默认单次结构化输出 `output_json` UTF-8 字节上限 |
| `ATENG_JOB_SHARDING_MAX_SHARDS` | `ateng.job.sharding.max-shards` | `10000` | `DynamicSharding` 单次 `SHARD_MAP` 最大允许分片数硬上限 |
| `ATENG_JOB_SHARDING_MAX_SHARD_PAYLOAD_BYTES` | `ateng.job.sharding.max-shard-payload-bytes` | `16384` | `DynamicSharding` 单个分片入参 JSON 最大 UTF-8 字节上限 |
| `ATENG_JOB_SHARDING_DISPATCH_BATCH_SIZE` | `ateng.job.sharding.dispatch-batch-size` | `500` | `SHARD_MAP` 分批幂等落盘单批条数 |
| `ATENG_JOB_SHARDING_REDUCE_PAGE_SIZE` | `ateng.job.sharding.reduce-page-size` | `200` | `SHARD_REDUCE` 游标分页流式读取默认每页条数（上限 `1000`） |
| `ATENG_JOB_WORKFLOW_MAX_NODES` | `ateng.job.workflow.max-nodes` | `200` | 单张 `WorkflowDag` 允许的最大节点数硬上限 |
| `ATENG_JOB_LOG_ES_ENABLED` | `ateng.job.log.es.enabled` | `false` | 内置 ES/OpenSearch 纯 JDK 日志与全局检索开关（四日志后端互斥；配套 `ATENG_JOB_LOG_ES_ENDPOINT` 等见第 19 节） |
| `ATENG_JOB_LOG_CLICKHOUSE_ENABLED` | `ateng.job.log.clickhouse.enabled` | `false` | 内置 ClickHouse 纯 JDK 列存日志与全局检索开关（四日志后端互斥；配套 `ATENG_JOB_LOG_CLICKHOUSE_ENDPOINT` 等见第 20 节） |
| `ATENG_JOB_EXPR_CEL_ENABLED` | `ateng.job.expr.cel.enabled` | `false` | 内置 `cel-java` 工作流条件表达式沙箱开关（激活 `capabilities.celExpression=true`，上限护栏见第 18 节） |
| `ATENG_JOB_CONSOLE_ENABLED` | `ateng.job.console.enabled` | `true` | 控制台 REST/SSE 与 SPA 开关 |
| `ATENG_JOB_CONSOLE_BASE_PATH` | `ateng.job.console.base-path` | `/ateng-job` | 控制台挂载子路径 |
| `ATENG_JOB_CONSOLE_TENANT_HEADER` | `ateng.job.console.tenant-header` | `X-Tenant-Id` | 控制面租户覆盖请求头名（避让宿主网关 `X-Tenant-Id` 强校验冲突） |
| `ATENG_JOB_CONSOLE_OPENAPI_ENABLED` | `ateng.job.console.openapi-enabled` | `true` | 是否暴露 `/api/v1/openapi.json` |
| `ATENG_JOB_CONSOLE_FRAME_ANCESTORS` | `ateng.job.console.frame-ancestors` | `'self'` | `CSP frame-ancestors` 白名单（逗号分隔） |
| `ATENG_JOB_CONSOLE_SSE_MAX_ACTIVE_STREAMS` | `ateng.job.console.sse-max-active-streams` | `100` | 单节点活跃 SSE 实时日志流上限 |
| `ATENG_JOB_SERVER_AUTH_MODE` | `ateng.job.server.auth.mode` | `NONE` | 五态轻鉴权：`NONE`（启动告警）、`STATIC_TOKEN`（纯无表）、`ACCESS_TOKEN`（单表托管令牌，见 `ADR-0014`）、`TRUSTED_HEADER`（企业 SSO 网关）、`TRUSTED_HEADER_OR_ACCESS_TOKEN`（网关嵌入与独立托管令牌双通道复合模式） |
| `ATENG_JOB_SERVER_STATIC_TOKEN` | `ateng.job.server.auth.static-token` | `""` | `STATIC_TOKEN` 单令牌或 `ACCESS_TOKEN` / `TRUSTED_HEADER_OR_ACCESS_TOKEN` 引导根令牌（均必填，建议 ≥32 位高熵随机串） |
| `ATENG_JOB_SERVER_STATIC_TOKEN_PRINCIPAL_ID` | `ateng.job.server.auth.static-token-principal-id` | `server-admin` | `STATIC_TOKEN` 单令牌或 `ACCESS_TOKEN` / `TRUSTED_HEADER_OR_ACCESS_TOKEN` 引导根令牌主体 ID（审计留痕） |
| `ATENG_JOB_SERVER_STATIC_TOKEN_DISPLAY_NAME` | `ateng.job.server.auth.static-token-display-name` | `Server Admin` | `STATIC_TOKEN` 单令牌或 `ACCESS_TOKEN` / `TRUSTED_HEADER_OR_ACCESS_TOKEN` 引导根令牌展示名 |
| `ATENG_JOB_SERVER_TRUSTED_USER_HEADER` | `ateng.job.server.auth.trusted-header.user-header` | `X-Forwarded-User` | 前置网关透传用户 ID 的请求头 |
| `ATENG_JOB_SERVER_TRUSTED_DISPLAY_NAME_HEADER` | `ateng.job.server.auth.trusted-header.display-name-header` | `X-Forwarded-User-Name` | 用户显示名请求头 |
| `ATENG_JOB_SERVER_TRUSTED_PERMISSIONS_HEADER` | `ateng.job.server.auth.trusted-header.permissions-header` | `X-Forwarded-Permissions` | 逗号分隔的权限原子请求头（显式空/非法值不回退默认权限） |
| `ATENG_JOB_SERVER_TRUSTED_WORKER_GROUPS_HEADER` | `ateng.job.server.auth.trusted-header.worker-groups-header` | `X-Forwarded-Worker-Groups` | 允许访问的 `WorkerGroup` 列表请求头 |
| `ATENG_JOB_SERVER_TRUSTED_TENANT_HEADER` | `ateng.job.server.auth.trusted-header.tenant-header` | `X-Forwarded-Tenant` | 可信租户请求头（仅 `TRUSTED_HEADER` 与 `NONE` 通道生效；令牌直连通道强制忽略） |
| `ATENG_JOB_SERVER_TRUSTED_AVAILABLE_TENANTS_HEADER` | `ateng.job.server.auth.trusted-header.available-tenants-header` | `X-Forwarded-Available-Tenants` | 可信代理向 `TENANT_ADMIN` 动态下发的逗号分隔可用租户清单头（仅 `TRUSTED_HEADER` 通道生效，净化上限 500 条） |
| `ATENG_JOB_SERVER_AUTH_TRUSTED_HEADER_DEFAULT_PERMISSIONS` | `ateng.job.server.auth.trusted-header.default-permissions` | `["ateng-job:read"]` | 网关未传权限头时的默认最小只读权限（走 Spring Boot Relaxed Binding） |
| `ATENG_JOB_SERVER_TRUSTED_SECRET_HEADER` | `ateng.job.server.auth.trusted-header.shared-secret-header` | `X-Ateng-Job-Proxy-Secret` | 防绕过网关伪造请求头的共享密钥头 |
| `ATENG_JOB_SERVER_TRUSTED_SECRET` | `ateng.job.server.auth.trusted-header.shared-secret` | `""` | 启用后使用恒定时间比对校验共享密钥；`TRUSTED_HEADER_OR_ACCESS_TOKEN` 模式下强制必填（建议 ≥32 位高熵随机串） |
| `ATENG_JOB_SERVER_MULTI_TENANT_ENABLED` | `ateng.job.server.multi-tenant.enabled` | `false` | 独立服务端是否启用多租户切换 |
| `ATENG_JOB_SERVER_MULTI_TENANT_AVAILABLE_TENANTS` | `ateng.job.server.multi-tenant.available-tenants` | `[]` | 可切换的租户标识列表（逗号分隔） |
| `ATENG_JOB_SERVER_WORKER_AUTH_MODE` | `ateng.job.server.worker-auth.mode` | `NONE` | `/internal/worker/*` 独立机器鉴权模式：`NONE`（启动告警）、`STATIC_TOKEN`、`HMAC_SHA256`（生产推荐） |
| `ATENG_JOB_SERVER_WORKER_AUTH_STATIC_TOKEN` | `ateng.job.server.worker-auth.static-token` | `""` | 机器 `STATIC_TOKEN` 模式下必填，与人机控制台令牌完全隔离 |
| `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GLOBAL_SECRET` | `ateng.job.server.worker-auth.hmac.global-secret` | `""` | `HMAC_SHA256` 全局回退密钥（已配置组专属密钥的 `WorkerGroup` 严禁回退） |
| `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_<GROUP>` | `ateng.job.server.worker-auth.hmac.group-secrets.<group>` | `{}` | 按 `WorkerGroup` 独立配置 HMAC 密钥（推荐工作组使用小写短横线 kebab-case；服务端自动将 `<GROUP>` 后缀转小写，若含 `_` 则在未被精确配置占用时同步注册 `-` 别名，例如 `..._COMBO_WORKERS` 可匹配 `combo-workers` 与 `combo_workers`；详见下方映射与冲突说明） |
| `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_MAX_CLOCK_SKEW` | `ateng.job.server.worker-auth.hmac.max-clock-skew` | `5m` | `X-Ateng-Worker-Timestamp` 允许的最大时间偏移防重放窗口 |
| `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_MAX_CACHED_NONCES` | `ateng.job.server.worker-auth.hmac.max-cached-nonces` | `100000` | 时间窗内有界 Nonce 防重放缓存容量上限 |
| `ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED` | `ateng.job.server.worker-transport.enabled` | `false` | 是否挂载 `/internal/worker/*` 跨库长轮询机器传输端点（默认关闭，开启时强烈建议配套 `HMAC_SHA256`） |
| `ATENG_JOB_SERVER_WORKER_TRANSPORT_DEFAULT_LONG_POLL_WAIT` | `ateng.job.server.worker-transport.default-long-poll-wait` | `20s` | `/internal/worker/claim` 未显式传参时的默认非阻塞挂起时长 |
| `ATENG_JOB_SERVER_WORKER_TRANSPORT_MAX_LONG_POLL_WAIT` | `ateng.job.server.worker-transport.max-long-poll-wait` | `30s` | `/internal/worker/claim` 单次长轮询挂起时长硬上限 |
| `ATENG_JOB_SERVER_WORKER_TRANSPORT_MAX_ACTIVE_LONG_POLLS` | `ateng.job.server.worker-transport.max-active-long-polls` | `1000` | 单台中心节点同时挂起的长轮询连接上限（超限自动退化为立即返回） |
| `ATENG_JOB_SERVER_WORKER_TRANSPORT_MAX_DECOMPRESSED_BODY_BYTES` | `ateng.job.server.worker-transport.max-decompressed-body-bytes` | `8388608` | 机器端点原始/gzip 解压后最大请求体字节数（默认 8 MiB 防压缩炸弹） |
| `ATENG_JOB_SERVER_WORKER_TRANSPORT_MAX_OUTPUT_BYTES` | `ateng.job.server.worker-transport.max-output-bytes` | `65536` | 远程 Worker 上报 `/internal/worker/complete` 时允许的 `output_json` UTF-8 字节硬上限（默认 64 KiB） |

> **按 `WorkerGroup` 环境变量 HMAC 密钥映射与优先级规则**：
> - **命名建议与双键兼容**：`WorkerGroup` 推荐统一使用小写短横线（kebab-case，如 `combo-workers`）。使用 `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS` 时，服务端按两阶段规则先注册原小写键 `combo_workers`，再补充连字符别名 `combo-workers`，无需改用特殊转义语法即可开箱命中。
> - **三级确定性优先级**：`规范属性精确键（YAML / CLI / SPRING_APPLICATION_JSON）` > `环境变量原键` > `环境变量连字符别名（_ → -）`。请勿在同一工作组上同时在 `application.yml` 与环境变量重复配置；当原键已被规范属性显式覆盖时，该环境变量的连字符别名会联动跳过，避免密钥轮换后旧环境变量残留生效。
> - **同集群防冲突与复杂字符兜底**：请避免在同一集群内混用仅 `_` 与 `-` 不同的两个工作组名；若确需并存，或工作组名包含大写字母、点号、同时混含 `_` 与 `-`（如 `team-a_v2`），请使用 YAML 或 `SPRING_APPLICATION_JSON` 精确声明：
>   ```bash
>   SPRING_APPLICATION_JSON='{"ateng":{"job":{"server":{"worker-auth":{"hmac":{"group-secrets":{"combo-workers":"YOUR_COMBO_WORKERS_HMAC_SECRET_32","combo_workers":"YOUR_LEGACY_UNDERSCORE_SECRET_32"}}}}}}}'
>   ```

> **Spring Boot Relaxed Binding 通用环境变量规则**：除上述显式绑定外，表中第 1~4 及第 8~20 节的**任意 `ateng.job.*` 配置项**均可直接通过大写下划线环境变量覆写——将 `.` 与 `-` 替换为 `_` 即可。例如 `ateng.job.retention.execution-retention` 对应 `ATENG_JOB_RETENTION_EXECUTION_RETENTION=14d`，`ateng.job.wakeup.postgres-listen-enabled` 对应 `ATENG_JOB_WAKEUP_POSTGRES_LISTEN_ENABLED=true`。

### 7. 纯 Java `JobEngineConfig` 参数对照（38 项）

脱离 Spring Boot 使用 `JobEngineConfig.builder()` 时，全部 38 个强类型构造参数与上方 Spring 属性一一对应：

| 分组 | `JobEngineConfig.Builder` 参数及默认值 |
| :--- | :--- |
| **节点与角色（5 项）** | `nodeId`（随机 `node-<uuid>`）、`workerGroup`（`default`）、`schedulerEnabled`（`true`）、`workerEnabled`（`true`）、`consoleEnabled`（`false`，纯 Java 默认无控制台） |
| **调度与巡检（5 项）** | `schedulerScanInterval`（`500ms`）、`schedulerBatchSize`（`100`）、`leaseSweepInterval`（`15s`）、`leaseSweepBatchSize`（`100`）、`workerOfflineThreshold`（`45s`） |
| **执行器、长轮询与自愈（12 项）** | `maxConcurrency`（`max(2, CPU*2)`）、`claimBatchSize`（默认等于 `maxConcurrency`）、`leaseDuration`（`60s`）、`heartbeatInterval`（`15s`）、`timeoutGracePeriod`（`5s`）、`pollMinBackoff`（`200ms`）、`pollMaxBackoff`（`2s`）、`claimLongPollWait`（`Duration.ZERO`，跨库长轮询单次挂起上限）、`shutdownTimeout`（`10s`）、`maxOutputBytes`（`65536`，结构化输出 `output_json` UTF-8 字节上限）、`virtualThreads`（读 `-Dateng.job.virtual-threads`）、`fatalExceptions`（`Set.of()`） |
| **动态切片护栏（4 项）** | `shardingMaxShards`（`10000`，单次 `SHARD_MAP` 最大允许分片数）、`shardingMaxShardPayloadBytes`（`16384`，单片入参 UTF-8 字节上限）、`shardingDispatchBatchSize`（`500`，分批幂等落盘批大小）、`shardingReducePageSize`（`200`，`SHARD_REDUCE` 流式游标分页大小） |
| **历史 Retention（8 项）** | `retentionEnabled`（`true`）、`retentionInterval`（`1h`）、`executionRetention`（`30d`）、`logRetention`（`7d`）、`offlineNodeRetention`（`24h`）、`definitionRevisionRetentionCount`（`100`，单定义保留的最新审计修订数上限）、`retentionBatchSize`（`500`）、`retentionBatchPause`（`100ms`） |
| **结构化日志（4 项）** | `logBatchSize`（`100`）、`logFlushInterval`（`250ms`）、`logMaxLinesPerExecution`（`50000`）、`mirrorLogToSlf4j`（`true`） |

### 8. 内置零代码 `HttpJob` 与防 SSRF 纵深护栏（`http-job.*`）

详见专题 [广播执行、排除日历、审计回滚与零代码 `HttpJob`](../guide/m2-governance-features.md#_4-零代码-httpjob-ateng-http-与防-ssrf-纵深护栏)。

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.http-job.enabled` | `false` | 是否启用内置 `ateng.http` 处理器（默认关闭，需显式按需开启） |
| `ateng.job.http-job.worker-group` | `""` | 独立出口 `WorkerGroup`（留空继承 `ateng.job.worker-group`；推荐设为 `http-egress` 隔离出网节点） |
| `ateng.job.http-job.connect-timeout` | `5s` | 默认 HTTP 建连超时 |
| `ateng.job.http-job.max-connect-timeout` | `60s` | 允许单任务覆写的最大建连超时上限 |
| `ateng.job.http-job.read-timeout` | `30s` | 默认单次 HTTP 请求读超时 |
| `ateng.job.http-job.max-read-timeout` | `5m` | 允许单任务覆写的最大读超时上限 |
| `ateng.job.http-job.max-redirects` | `5` | 允许跟随重定向的最大跳数上限（`0..20`，每跳建连前实时 DNS 校验 SSRF） |
| `ateng.job.http-job.max-response-body-bytes` | `1048576` | 单次响应体最大读取字节数（默认 1 MiB，超限立即终止防 OOM） |
| `ateng.job.http-job.log-body-preview-chars` | `512` | 执行日志中输出的响应体预览字符上限（`0` 表示关闭） |
| `ateng.job.http-job.ssrf.allow-cidrs` | `[]` | 显式放行的受信任内网 CIDR 白名单（如 `10.20.0.0/16`、`172.16.10.0/24`） |
| `ateng.job.http-job.ssrf.allow-hosts` | `[]` | 显式放行的受信任主机名白名单（支持精确主机名与 `*.svc.cluster.local` 前缀通配符，禁止纯 `*`） |
| `ateng.job.http-job.ssrf.block-cloud-metadata` | `true` | 云厂商元数据地址硬阻断（AWS/GCP/Azure/阿里云/腾讯云等），默认即使配置了宽泛白名单亦不可意外放通 |
| `ateng.job.http-job.env.allowed-prefixes` | `["ATENG_JOB_HTTP_SECRET_"]` | 允许 `${ENV_VAR}` 占位符解析的环境变量前缀白名单（大小写敏感，每项须匹配 `^[A-Za-z_][A-Za-z0-9_]*$`，严禁空串与 `*`；显式设为 `[]` 彻底禁用环境变量替换，防止读取数据库密码或服务端根令牌） |

### 9. 跨库 HTTP 长轮询传输与机器鉴权（`ateng-job-transport-http`）

> **场景痛点**：跨库微服务集群按限界上下文独立建库，不允许业务节点直连调度中心数据库，也拒绝为任务调度开放双向入站端口或引入重型 Netty/gRPC 依赖。通过 `ateng-job-transport-http`（纯 JDK 17 `HttpClient` 零三方依赖）对接 `ateng-job-server` 的 `/internal/worker/*` 非阻塞长轮询端点，即可仅凭单向出站 HTTP/HTTPS 完成零 DB 远程执行闭环。

#### 复制即用最小代码（纯 Java 零数据库远程 Worker）

```java
HttpPullTransportConfig transportConfig = HttpPullTransportConfig
        .builder("https://hub1.internal:8080,https://hub2.internal:8080")
        .defaultWorkerGroup("orders")
        .authConfig(WorkerAuthConfig.hmacSha256ForGroup("orders", "YOUR_ORDERS_HMAC_SECRET_MIN_32_CHARS"))
        .maxRetries(3)
        .gzipLogsEnabled(true)
        .build();

try (HttpPullTransport transport = new HttpPullTransport(transportConfig);
     JobEngine remoteWorker = JobEngine.builder()
             .config(JobEngineConfig.builder()
                     .nodeId("order-worker-01")
                     .workerGroup("orders")
                     .schedulerEnabled(false)
                     .workerEnabled(true)
                     .consoleEnabled(false)
                     .claimLongPollWait(Duration.ofSeconds(20))
                     .build())
             .executionTransport(transport)
             .jsonCodec(new DefaultJobJsonCodec())
             .registerHandler(myOrderHandler)
             .build()) {
    remoteWorker.start();
}
```

#### 预期运行态与落库形态
- 启动期远程节点自动将本地 `JobHandler` 元数据与 DTO JSON Schema 上报至 `POST /internal/worker/handlers/register`，中心按 DB-Wins 规则幂等建档（不覆盖运维在线配置）；
- `ateng_job_worker_node` 登记为 `status = 'ONLINE'`、`transport_mode = 'HTTP_PULL'`，优雅停机后主动注销为 `OFFLINE`；
- 全部认领、租约续期、退避重试与终态结算时间一律由中心 `DatabaseSyncedClock` 裁决，忽略远程节点墙上时钟；
- `complete`/`retry`/`logs` 遇网络瞬时错误或 5xx 自动携 `Idempotency-Key` 指数退避重试（≤3 次）并在多 Hub 故障时短熔断切流；跨 `WorkerGroup` 越权操作直接返回 `403 WORKER_GROUP_FORBIDDEN`。

### 10. Redis 无状态 Pub/Sub 唤醒插件（`ateng-job-plugin-wakeup-redis`）

> **场景痛点**：在 MySQL / 达梦 / 多副本大集群场景中，各节点若仅依赖短间隔数据库轮询会持续消耗连接池与 CPU，而拉长轮询间隔又会牺牲实时入队触发延迟；直接把任务塞进 Redis ZSet 则会破坏关系数据库唯一事实源与事务一致性。引入物理隔离的接缝二插件 **`ateng-job-plugin-wakeup-redis`**（仅依赖 MIT 协议 Lettuce）后，任务数据仍 100% 落库 RDBMS，Redis 仅承载极简无状态广播信号，跨节点唤醒延迟压降至亚 10ms，且 Redis 宕机或重启时自动静默降级回数据库轮询、零丢任务。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

> **适用范围说明**：本插件物理独立于 `ateng-job-plugins/`，不会经 `ateng-job-spring-boot-starter` 隐式传递；在嵌入式业务应用中按需声明以下坐标后开启开关即可生效。独立发行版 `ateng-job-server` 已原位内置本插件（默认关闭），直接设置 `ATENG_JOB_WAKEUP_REDIS_ENABLED=true` 即可零重打包激活。

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-wakeup-redis</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（Spring Boot 自动装配，默认关闭须显式开启）

**复用宿主已有的 `LettuceConnectionFactory`（推荐，零重复配地址与凭据）**

```yaml
ateng:
  job:
    worker:
      poll-min-backoff: 2s       # 启用 Redis 唤醒后可安心拉长数据库空轮询间隔
      poll-max-backoff: 10s
    wakeup:
      redis:
        enabled: true            # 显式开启后自动在 AtengJobAutoConfiguration 之前接管 ScheduleWakeupNotifier
        reuse-host-connection: true
        channel-prefix: "ateng:job:wakeup:"
        sharded-pub-sub: false   # Redis 7.0+ Cluster 推荐置 true 启用 SPUBLISH/SSUBSCRIBE 分片广播
```

**独立 Redis URI / Sentinel / Cluster 连接配置（脱离 Spring Data Redis 亦可用）**

```yaml
ateng:
  job:
    wakeup:
      redis:
        enabled: true
        reuse-host-connection: false
        mode: CLUSTER            # 可选 STANDALONE / SENTINEL / CLUSTER
        nodes:
          - "10.0.0.11:7001"
          - "10.0.0.12:7002"
        username: "YOUR_REDIS_USER"
        password: "${REDIS_WAKEUP_PASSWORD}"
        ssl: true
        sharded-pub-sub: true    # 按频道槽位路由至分片主节点，避免集群全节点广播风暴
        channel-prefix: "ateng:job:wakeup:"
        command-timeout: 2s
        connect-timeout: 2s
        initial-reconnect-backoff: 1s
        max-reconnect-backoff: 30s
        error-log-interval: 30s
```

#### 全量属性表（`ateng.job.wakeup.redis.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.wakeup.redis.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才接管 `ScheduleWakeupNotifier` |
| `ateng.job.wakeup.redis.reuse-host-connection` | `true` | 宿主存在 `LettuceConnectionFactory` 且未显式指定 `uri`/`nodes` 时，自动复用宿主拓扑、认证、TLS 与共享 `ClientResources`（插件停机绝不误关宿主资源） |
| `ateng.job.wakeup.redis.channel-prefix` | `ateng:job:wakeup:` | 无状态 Pub/Sub 频道前缀（最终频道名为 `<channel-prefix><workerGroup>`，禁含空白或控制字符） |
| `ateng.job.wakeup.redis.sharded-pub-sub` | `false` | 开启 Redis 7.0+ 分片广播（`SPUBLISH`/`SSUBSCRIBE`/`SUNSUBSCRIBE`） |
| `ateng.job.wakeup.redis.mode` | `STANDALONE` | 独立连接拓扑：`STANDALONE` / `SENTINEL` / `CLUSTER` |
| `ateng.job.wakeup.redis.uri` | `""` | 独立 Redis URI（如 `redis://127.0.0.1:6379/0`、`rediss://...`、`redis-sentinel://...`） |
| `ateng.job.wakeup.redis.nodes` | `[]` | 独立节点地址列表（`host:port` 或 IPv6 `[::1]:6379`） |
| `ateng.job.wakeup.redis.sentinel-master` | `""` | `SENTINEL` 模式主节点名 |
| `ateng.job.wakeup.redis.username` / `password` | `""` | 数据节点 ACL 用户名与密码（日志与 `toString()` 自动脱敏） |
| `ateng.job.wakeup.redis.sentinel-username` / `sentinel-password` | `""` | `SENTINEL` 哨兵节点独立认证凭据 |
| `ateng.job.wakeup.redis.database` | `0`（或继承 URI/宿主） | 逻辑库编号（`CLUSTER` 模式自动忽略） |
| `ateng.job.wakeup.redis.ssl` / `verify-peer` | `false` / `true` | 是否开启 TLS 与证书主机名校验 |
| `ateng.job.wakeup.redis.command-timeout` / `connect-timeout` | `2s` / `2s` | 单条命令与 TCP 建连超时 |
| `ateng.job.wakeup.redis.initial-reconnect-backoff` / `max-reconnect-backoff` | `1s` / `30s` | 启动期建连失败、重订阅协调循环及插件自有 Lettuce 客户端的指数退避重试区间（复用宿主共享 `ClientResources` 时，底层连接重连退避遵循宿主配置） |
| `ateng.job.wakeup.redis.error-log-interval` | `30s` | 故障降级期间限频 `WARN` 告警窗口（`0s` 表示不限频），防高并发入队日志风暴 |
| `ateng.job.wakeup.redis.shutdown-quiet-period` / `shutdown-timeout` | `100ms` / `2s` | 停机释放插件自有 Lettuce 客户端的静默期与总超时 |

#### 预期运行态日志与故障零损形态

```text
INFO  AtengJobRedisWakeupAutoConfiguration -- 已启用 ateng-job Redis 无状态唤醒插件（复用宿主 LettuceConnectionFactory 配置: STANDALONE(nodes=[10.0.0.10:6379]), sharedClientResources=true）
INFO  RedisScheduleWakeupNotifier -- Redis 无状态唤醒通道已就绪 [STANDALONE(nodes=[10.0.0.10:6379])]，模式=STANDARD(PUBLISH/SUBSCRIBE)，活跃工作组数=1
```

- **正常态**：节点 A `TransactionalEnqueue` 提交或周期扫描后零延迟唤醒本 JVM 并异步 `PUBLISH`/`SPUBLISH`，跨节点在亚 10ms 级收到信号立刻认领执行；
- **Redis 宕机 / 重启降级态**：`notifyDue()` 与调度扫描捕获异常并按 `error-log-interval` 限频记录 `WARN`，**绝不抛出未受控异常中断业务事务**；底层采用 `DisconnectedBehavior.REJECT_COMMANDS` 防止断连期命令积压 OOM；各 Worker 节点静默依赖数据库自适应轮询零丢任务继续消费；
- **自动恢复态**：Redis 恢复后 Lettuce 自动重连，后台协调线程自动重订阅全部活跃 `WorkerGroup` 频道并在切换回 `LISTENING` 前执行一次本地补偿唤醒，恢复即时触发体验。

### 11. Grafana Loki 3.0+ 纯 JDK 零 SDK 日志存储插件（`ateng-job-plugin-log-loki`）

> **场景痛点**：高频批量任务每次运行可产生数万行结构化执行日志，若全部长期写入关系数据库 `ateng_job_execution_log` 表会显著放大主库写入 IOPS 与磁盘容量；而直接引入第三方 Loki SDK 或将 `execution_id` 写入 Loki Stream Label，又会带来额外依赖体积、许可证风险或索引基数爆炸。引入物理隔离的接缝三插件 **`ateng-job-plugin-log-loki`**（100% 纯 JDK 17 `HttpClient` + `WebSocket`，零第三方 HTTP/JSON/Loki SDK 依赖），可将执行日志无缝外置至 Grafana Loki 3.0+（高基数字段全部落入 Structured Metadata），并支持实时 WebSocket 尾随与反代受阻自动降级短轮询。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

> **适用范围说明**：本插件物理独立于 `ateng-job-plugins/`，不会经 `ateng-job-spring-boot-starter` 隐式传递；仅要求目标 Grafana Loki 为 **3.0+ 版本且开启 `limits_config.allow_structured_metadata: true`**（搭配 `tsdb v13` Schema）。嵌入式应用按需引入坐标后开启即可接管 `JdbcJobLogStore`；独立发行版 `ateng-job-server` 已原位内置本插件（默认关闭），直接设置 `ATENG_JOB_LOG_LOKI_ENABLED=true` 即可激活（与 `log-s3` 互斥快速失败）。

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-log-loki</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（Spring Boot 自动装配，默认关闭须显式开启）

```yaml
ateng:
  job:
    log:
      loki:
        enabled: true                    # 显式开启后自动在 AtengJobAutoConfiguration 之前接管 JobLogStore
        endpoint: "https://loki.internal:3100"
        scope-org-id: "ateng-prod"       # 多租户 Loki 写入 X-Scope-OrgID 请求头（单租户可省略）
        auth-mode: BEARER                # NONE / BASIC / BEARER
        bearer-token: "${LOKI_API_TOKEN}"
        service-label: "ateng-job"
        default-worker-group: "default"
        gzip-enabled: true               # Push 请求体开启 GZIP 压缩节省带宽
        websocket-tail-enabled: true     # 优先走纯 JDK WebSocket /loki/api/v1/tail，受阻自动降级短轮询
```

#### 全量属性表（`ateng.job.log.loki.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.log.loki.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才接管 `JobLogStore`（受全局 `ateng.job.enabled` 约束；严禁与 `ateng.job.log.s3.enabled=true` 同时开启，双开将在容器刷新阶段抛出 `IllegalStateException` 快失败） |
| `ateng.job.log.loki.endpoint` | `http://127.0.0.1:3100` | Loki 服务根地址（支持 `http`/`https` 及网关子路径，禁止查询串与片段；日志中自动脱敏内嵌凭据） |
| `ateng.job.log.loki.scope-org-id` | `""` | 可选 Loki 多租户请求头 `X-Scope-OrgID`，非空时自动注入 Push、QueryRange 与 WebSocket Tail 全部请求 |
| `ateng.job.log.loki.auth-mode` | `NONE` | 鉴权模式：`NONE`（无鉴权头）、`BASIC`（需填 `username`/`password`）、`BEARER`（需填 `bearer-token`） |
| `ateng.job.log.loki.username` / `password` | `""` | `BASIC` 模式凭据（日志与 `toString()` 严格脱敏） |
| `ateng.job.log.loki.bearer-token` | `""` | `BEARER` 模式令牌（日志与 `toString()` 严格脱敏） |
| `ateng.job.log.loki.service-label` | `ateng-job` | 低基数 `service` Stream Label 值（≤128 字符，禁含控制字符） |
| `ateng.job.log.loki.default-worker-group` | `default` | 独立模式或无法解析执行元数据时兜底写入的低基数 `worker_group` 标签值 |
| `ateng.job.log.loki.gzip-enabled` | `true` | `POST /loki/api/v1/push` 是否开启 GZIP 请求体压缩 |
| `ateng.job.log.loki.websocket-tail-enabled` | `true` | `tail()` 是否优先通过纯 JDK `WebSocket` 订阅 `/loki/api/v1/tail`；设为 `false` 时直接走 `query_range` 短轮询 |
| `ateng.job.log.loki.connect-timeout` / `request-timeout` | `5s` / `10s` | HTTP/WebSocket 建连超时与单次 Push/QueryRange 请求超时 |
| `ateng.job.log.loki.max-push-retries` | `3` | Push 遇网络抖动、HTTP `429` 或 `5xx` 时的最大重试次数（`0..10`；`4xx` 除 `429` 外快速失败不重试） |
| `ateng.job.log.loki.retry-initial-backoff` | `100ms` | Push 指数退避重试初始等待间隔（逐次翻倍，封顶 `5s`） |
| `ateng.job.log.loki.max-lines-per-execution` | `50000` | 单次 `JobExecution` 日志软上限，超限时自动追加唯一一条 `SYSTEM` 截断提示并静默丢弃后续行（若需调大至 >50000，须同步调大引擎侧 `ateng.job.log.max-lines-per-execution`） |
| `ateng.job.log.loki.query-lookback` | `7d` | 无法获取执行创建时间元数据时向后回溯查询的历史时间窗口 |
| `ateng.job.log.loki.max-query-limit` | `5000` | 单次向 Loki `/loki/api/v1/query_range` 申请的最大条目数上限（`1..50000`，超限时自动多窗口推进翻页） |
| `ateng.job.log.loki.tail-poll-interval` | `500ms` | 尾随执行终态探测周期及 WebSocket 降级为短轮询时的轮询间隔（最小 `10ms`） |
| `ateng.job.log.loki.tail-batch-size` | `200` | 尾随订阅单批回调 `LogTailListener.onLogs` 的最大条目数（`1..5000`） |
| `ateng.job.log.loki.terminal-drain-delay` | `150ms` | 探测到执行进入终态后等待 Loki Ingester 内存索引可见并排空尾批日志的宽限时长 |

#### 预期运行态日志与 Loki 3.0+ 落库形态

```text
INFO  AtengJobLokiLogAutoConfiguration -- 已启用 ateng-job Grafana Loki 3.0+ 日志存储插件 [endpoint=https://loki.internal:3100, gzip=true, wsTail=true, auth=BEARER]
```

- **严格低基数标签 + Structured Metadata 落库形态**：推送至 `/loki/api/v1/push` 的 Stream Labels 仅包含 `service`、`tenant_id`、`worker_group` 三个低基数维度；高基数字段均写入三元组第 3 个元素的 Structured Metadata 对象中：
  ```json
  {
    "streams": [
      {
        "stream": { "service": "ateng-job", "tenant_id": "default", "worker_group": "orders" },
        "values": [
          [
            "1798540800123000001",
            "order settled successfully",
            { "execution_id": "019c...", "attempt": "1", "seq": "1", "level": "INFO", "logged_at_ms": "1798540800123" }
          ]
        ]
      }
    ]
  }
  ```
- **实时尾随与自动降级**：`tail()` 先经 `query_range` 完成断点历史补齐，再优先建立纯 JDK `WebSocket` 订阅 `/loki/api/v1/tail`（支持多帧文本重组与 `(attempt, seq)` 严格去重排序）；当反向代理或网关拒绝 WebSocket 升级（如 HTTP `426`/`429`）或长连接运行期断开时，自动记录 `WARN` 并无缝切换至 `query_range` 短轮询续跑；探测到任务进入终态并排空尾批日志后回调唯一一次 `onComplete()`，取消订阅即刻释放 WebSocket 与后台线程。

### 12. S3 / MinIO 纯 JDK SigV4 热缓冷归日志存储插件（`ateng-job-plugin-log-s3`）

> **场景痛点**：长周期合规审计往往要求留存数月乃至数年的任务执行日志，若长期堆积在关系库 `ateng_job_execution_log` 表会导致主库磁盘膨胀与备份拖慢，而引入官方 AWS SDK v2 又会带入约 15~20 MB 传递依赖。引入物理隔离的接缝三插件 **`ateng-job-plugin-log-s3`**（纯 JDK 17 `HttpClient` + 自研标准 AWS SigV4 签名，零 AWS/MinIO SDK 依赖），可在运行期复用关系表作为多副本一致热缓冲承接实时 SSE 尾看，任务终态后自动压缩 `.jsonl.gz` 归档至 S3 / MinIO / 阿里云 OSS / 腾讯云 COS / 华为云 OBS 并清理热行，且由调度节点周期 Retention 兜底补归确保节点崩溃零漏归。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

> **适用范围说明**：本插件物理独立于 `ateng-job-plugins/`，不会经 `ateng-job-spring-boot-starter` 隐式传递；嵌入式应用按需声明以下坐标并显式开启开关即可同时接管 `JobLogStore`、`RetentionStore`（自动装饰兜底补归）与终态异步归档旁路监听。独立发行版 `ateng-job-server` 已原位内置本插件（默认关闭），直接设置 `ATENG_JOB_LOG_S3_ENABLED=true` 即可激活（与 `log-loki` 互斥快速失败）。

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-log-s3</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（Spring Boot 自动装配，默认关闭须显式开启）

**MinIO / 自建对象存储（Path-Style 寻址）**

```yaml
ateng:
  job:
    log:
      s3:
        enabled: true                    # 显式开启后自动接管 JobLogStore 与 RetentionStore 兜底补归
        endpoint: "http://minio.internal:9000"
        region: "us-east-1"
        bucket: "ateng-job-logs"
        access-key: "${S3_ACCESS_KEY}"
        secret-key: "${S3_SECRET_KEY}"
        addressing-style: PATH_STYLE     # MinIO / 自建对象存储推荐 PATH_STYLE
        auto-create-bucket: false        # 生产推荐由运维预先建桶并配置原生 Bucket Lifecycle
```

**AWS S3 / 阿里云 OSS / 腾讯云 COS / 华为云 OBS（Virtual-Hosted-Style 寻址）**

```yaml
ateng:
  job:
    log:
      s3:
        enabled: true
        endpoint: "https://oss-cn-hangzhou.aliyuncs.com"
        region: "oss-cn-hangzhou"
        bucket: "ateng-job-prod-logs"
        key-prefix: "prod"
        access-key: "${S3_ACCESS_KEY}"
        secret-key: "${S3_SECRET_KEY}"
        session-token: "${S3_SESSION_TOKEN:}"
        addressing-style: VIRTUAL_HOSTED_STYLE
        segment-archive-threshold: 10000
        archive-grace-period: 2s
```

#### 全量属性表（`ateng.job.log.s3.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.log.s3.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才接管 `JobLogStore` 与 `RetentionStore`（受全局 `ateng.job.enabled` 与存在 `DataSource` 约束；严禁与 `ateng.job.log.loki.enabled=true` 同时开启，双开将在容器刷新阶段抛出 `IllegalStateException` 快失败） |
| `ateng.job.log.s3.endpoint` | `http://127.0.0.1:9000` | 对象存储服务端点（支持 `http`/`https`，禁止内嵌凭据、查询串与片段；日志中自动脱敏） |
| `ateng.job.log.s3.region` | `us-east-1` | AWS SigV4 签名使用的区域标识 |
| `ateng.job.log.s3.bucket` | `""`（启用时必填） | 目标存储桶名称（3..63 位小写字母/数字/连字符/点号） |
| `ateng.job.log.s3.key-prefix` | `""` | 可选全局对象键前缀（留空时路径自 `tenants/...` 起始） |
| `ateng.job.log.s3.access-key` / `secret-key` | `""`（启用时必填） | S3 访问密钥对（日志与 `toString()` 严格脱敏，禁止控制字符） |
| `ateng.job.log.s3.session-token` | `""` | 可选 STS 临时安全令牌（自动注入并签入 `x-amz-security-token`） |
| `ateng.job.log.s3.addressing-style` | `PATH_STYLE` | 寻址模式：`PATH_STYLE`（`endpoint/bucket/key`，适配 MinIO）或 `VIRTUAL_HOSTED_STYLE`（`bucket.host/key`，适配公有云 S3/OSS/COS/OBS） |
| `ateng.job.log.s3.connect-timeout` / `request-timeout` | `5s` / `30s` | HTTP 建连超时与单次对象读写超时 |
| `ateng.job.log.s3.max-retries` | `3` | 请求遭遇网络抖动、HTTP `408`/`429`/`5xx` 时的最大重试次数（`0..10`） |
| `ateng.job.log.s3.retry-initial-backoff` | `100ms` | 指数退避重试初始等待间隔（逐次翻倍，封顶 `5s`） |
| `ateng.job.log.s3.max-lines-per-execution` | `50000` | 单次 `JobExecution` 日志软上限（若需调大至 >50000，须同步调大引擎侧 `ateng.job.log.max-lines-per-execution`） |
| `ateng.job.log.s3.tail-poll-interval` | `500ms` | 实时 SSE 尾随热表轮询间隔（最小 `10ms`） |
| `ateng.job.log.s3.tail-batch-size` | `200` | 尾随单批回调条目数上限（`1..5000`） |
| `ateng.job.log.s3.async-archive-enabled` | `true` | 执行进入终态时是否立即异步触发 S3 压缩归档（设为 `false` 时仅由周期 Retention 扫表兜底补归） |
| `ateng.job.log.s3.segment-archive-threshold` | `10000` | 运行期热表分段归档行数阈值（`0` 表示关闭运行期分段，仅终态统一归档） |
| `ateng.job.log.s3.archive-grace-period` | `2s` | 执行进入终态后的归档宽限期，便于在途 SSE 实时订阅平滑排空热表 |
| `ateng.job.log.s3.archive-batch-size` | `50` | 单轮周期 Retention 兜底扫表最多补归的终态执行实例数（`1..500`） |
| `ateng.job.log.s3.archive-worker-threads` | `2` | 后台异步归档工作线程池大小（`1..16`） |
| `ateng.job.log.s3.auto-create-bucket` | `false` | 首次归档前是否自动 `HEAD`/`PUT` 探测建桶（仅建议本地开发测试开启） |

#### 预期运行态日志与冷归档对象形态

```text
INFO  AtengJobS3LogAutoConfiguration -- 已启用 ateng-job S3/MinIO 热缓冷归日志存储插件 [endpoint=http://minio.internal:9000, bucket=ateng-job-logs, region=us-east-1, style=PATH_STYLE, asyncArchive=true, segmentThreshold=10000]
```

- **规范对象键与 UTF-8 `.jsonl.gz` 内容形态**：
  - 终态权威归档路径：`[keyPrefix/]tenants/{tenantId}/{yyyy}/{MM}/{dd}/{executionId}/attempt-{n}.jsonl.gz`（按执行创建时间的 UTC 日期分目录）；
  - 解压后每行为紧凑 UTF-8 JSON 对象（可直接用 `zcat`/`jq`/Athena/Trino 离线检索）：
    ```json
    {"executionId":"019c...","attempt":1,"seq":1,"tenantId":"default","level":"INFO","loggedAt":1798540800123,"message":"order settled successfully"}
    ```
- **零漏归、防误删与冷对象淘汰**：
  - 仅在对象存储返回 `200 OK` 确认对象落盘后，才按已归档最高序号水位删除对应的 `ateng_job_execution_log` 热表行；若 S3 临时故障则完整保留热行，且 `S3ArchivingRetentionStore` 自动暂缓删除待归档终态执行与旧热行；
  - 调度节点在周期 Retention 节拍自动扫描“冷表已终态但热表仍有残余日志”的 `execution_id` 执行幂等补归，防单节点终态崩溃漏归且零新增归档状态表；冷对象的长期过期淘汰直接由对象存储原生 Bucket Lifecycle 策略管控。

### 13. Webhook 纯 JDK 零 SDK 旁路事件插件（`ateng-job-plugin-event-webhook`）

> **场景痛点**：生产环境往往需要将任务终态或三阶防风暴告警即时推送至企业告警中台、PagerDuty、飞书/钉钉/企业微信网关或自研 Webhook 服务，若在同步回调中直连外部 HTTP 端点，一旦下游超时或积压就会拖慢主调度终态结算，且开放任意出网 URL 易引发 SSRF 风险。引入物理隔离的接缝四插件 **`ateng-job-plugin-event-webhook`**（100% 纯 JDK 17 `HttpClient` + `HmacSHA256`，零第三方 HTTP/JSON SDK 依赖），基于共享有界异步背压基座实现微秒级非阻塞接入、强制内置防 SSRF 纵深护栏、可选 `X-Ateng-Job-Signature` 防篡改签名与 Micrometer 软桥接观测。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

> **适用范围说明**：本插件物理独立于 `ateng-job-plugins/`，不会经 `ateng-job-spring-boot-starter` 隐式传递；开启后自动注册为独立 `ExecutionEventSink` Bean，由核心引擎聚合至 `CompositeExecutionEventSink`，与默认 `LoggingAlertExecutionEventSink` 及其他事件插件并存互不覆盖。

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-event-webhook</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（Spring Boot 自动装配，默认关闭须显式开启）

```yaml
ateng:
  job:
    event:
      webhook:
        enabled: true
        url: "https://alert-gateway.example.com/ateng-job/events"
        signing-secret: "${ATENG_JOB_WEBHOOK_SECRET}"
        included-events:
          - ALERT_TRIGGERED
          - ALERT_RECOVERED
          - EXECUTION_FAILED
        headers:
          Authorization: "Bearer ${ALERT_GATEWAY_TOKEN}"
          X-Env: "prod"
        ssrf:
          # 内网告警网关需显式按主机名或 CIDR 白名单放行；云厂商元数据默认始终硬拦截
          allow-hosts:
            - "alert-gateway.internal"
          block-cloud-metadata: true
        queue-capacity: 1024
        max-retries: 3
```

#### 全量属性表（`ateng.job.event.webhook.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.event.webhook.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才激活（受全局 `ateng.job.enabled` 约束） |
| `ateng.job.event.webhook.url` | `""`（启用时必填） | 目标 Webhook 地址（仅允许 `http`/`https`，严禁内嵌 `user:pass@`、换行或控制字符；日志与异常自动剥离查询串） |
| `ateng.job.event.webhook.method` | `POST` | HTTP 推送方法（仅允许 `POST` / `PUT`） |
| `ateng.job.event.webhook.headers` | `{}` | 附加静态自定义 HTTP 请求头（严禁覆盖 `Host`/`Content-Length` 等受限头；敏感头在日志中自动掩码） |
| `ateng.job.event.webhook.signing-secret` | `""` | 可选 HMAC-SHA256 签名密钥；非空时对原始 UTF-8 JSON 请求体计算 `sha256=<64位小写hex>` 写入签名头 |
| `ateng.job.event.webhook.signature-header` | `X-Ateng-Job-Signature` | 防篡改签名请求头名称（开启签名时防止被静态 `headers` 同名项覆盖） |
| `ateng.job.event.webhook.connect-timeout` / `request-timeout` | `5s` / `10s` | HTTP 建连超时与单次请求超时 |
| `ateng.job.event.webhook.max-redirects` | `0` | 允许跟随的重定向最大跳数（`0..5`，默认 `0` 禁止跟随；仅允许保留方法与 JSON 载荷的 `307`/`308`，每跳重新执行实时 DNS 防 SSRF 校验并剥离跨域敏感头与签名） |
| `ateng.job.event.webhook.ssrf.allow-cidrs` / `allow-hosts` | `[]` | Webhook 独立防 SSRF 白名单（与 `ateng.job.http-job.ssrf` 安全域隔离；支持精确主机名或 `*.domain` 前缀） |
| `ateng.job.event.webhook.ssrf.block-cloud-metadata` | `true` | 是否硬拦截 AWS/GCP/Azure/阿里云/腾讯云元数据地址（优先级高于全部白名单） |
| `ateng.job.event.webhook.included-events` | 全部 7 类事件 | 允许投递的事件类型白名单（`EXECUTION_STARTED` / `EXECUTION_SUCCEEDED` / `EXECUTION_FAILED` / `EXECUTION_CANCELLED` / `EXECUTION_DISCARDED` / `ALERT_TRIGGERED` / `ALERT_RECOVERED`） |
| `ateng.job.event.webhook.queue-capacity` | `1024` | 异步有界内存队列容量（`1..1000000`）；队列打满时立即非阻塞丢弃，绝不阻塞主调度路径 |
| `ateng.job.event.webhook.worker-threads` | `1` | 独立后台守护派发线程数（`1..16`，默认 `1` 保障顺序派发） |
| `ateng.job.event.webhook.virtual-threads` | 继承 `ateng.job.virtual-threads` | 是否优先使用 JDK 21+ 虚拟线程派发（JDK 17 自动回退平台守护线程） |
| `ateng.job.event.webhook.max-retries` | `3` | 单事件遇网络异常、HTTP `408`/`429`/`5xx` 时的最大退避重试次数（`0..10`；SSRF 拦截与其他 `4xx` 立即快速失败） |
| `ateng.job.event.webhook.retry-initial-backoff` / `retry-max-backoff` | `200ms` / `5s` | 指数退避初始间隔与封顶上限 |
| `ateng.job.event.webhook.shutdown-timeout` | `5s` | 优雅停机排空队列等待上限 |
| `ateng.job.event.webhook.error-log-interval` | `30s` | 队列满降级与投递失败告警日志的最小限频周期（防高并发日志风暴） |

#### 预期运行态请求形态、验签与 Micrometer 指标

```text
POST /ateng-job/events HTTP/1.1
Content-Type: application/json; charset=UTF-8
User-Agent: ateng-job-event-webhook
X-Ateng-Job-Event: ALERT_TRIGGERED
X-Ateng-Job-Execution-Id: 019c8a4b-6e9f-7000-8000-000000000001
X-Ateng-Job-Signature: sha256=e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855

{"type":"ALERT_TRIGGERED","executionId":"019c8a4b-6e9f-7000-8000-000000000001","tenantId":"default","definitionKey":"billing-settle","workerGroup":"billing","handlerName":"billingSettleHandler","attempt":3,"occurredAt":1798540800123,"summary":"连续失败 3 次","errorCode":"DOWNSTREAM_503","errorMessage":"支付网关超时","consecutiveFailures":3,"suppressedAlertCount":2}
```

- **接收端验签口径**：对原始 HTTP 请求体 UTF-8 字节计算 `HMAC-SHA256(signingSecret, rawBodyBytes)`，转为 64 位小写十六进制并拼上 `sha256=` 前缀，使用常量时间比对验证 `X-Ateng-Job-Signature`；
- **Micrometer 软桥接指标**（类路径存在 `MeterRegistry` 且 `ateng.job.metrics.enabled=true` 时自动注册，无 `micrometer-core` 零报错）：
  - `ateng.job.event.queue.size`（Gauge，tag: `channel=webhook`）
  - `ateng.job.event.enqueued` / `ateng.job.event.delivered` / `ateng.job.event.retried`（Counter，tags: `channel`, `event_type`）
  - `ateng.job.event.delivery.duration`（Timer，tags: `channel`, `event_type`）
  - `ateng.job.event.dropped`（Counter，tags: `channel`, `event_type`, `reason=queue_full|filtered|closed`）
  - `ateng.job.event.failed`（Counter，tags: `channel`, `event_type`, `reason=exhausted|non_retryable|interrupted`）

### 14. Apache Kafka 旁路事件插件（`ateng-job-plugin-event-kafka`）

> **场景痛点**：大型微服务与数据平台常需将全量任务执行终态与告警事件统一汇入 Apache Kafka，供审计数仓、监控告警中心或下游消费组解耦订阅，但绝不能将 Kafka 引入调度派发主链路或因 Broker 抖动阻塞数据库终态提交。引入物理隔离的接缝四插件 **`ateng-job-plugin-event-kafka`**（仅依赖 Apache-2.0 `org.apache.kafka:kafka-clients`，零 Spring Kafka 全家桶强制传递），复用共享异步背压与降级基座，支持按任务定义或执行实例分区保序广播，并可自动复用宿主既有 `spring.kafka.*` 集群与安全配置。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-event-kafka</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（Spring Boot 自动装配，默认关闭须显式开启）

**方式一：独立配置 Kafka Broker 地址**

```yaml
ateng:
  job:
    event:
      kafka:
        enabled: true
        bootstrap-servers: "10.0.0.11:9092,10.0.0.12:9092"
        topic: "ateng.job.events"
        partition-key-strategy: DEFINITION_KEY   # 同定义事件落入同一分区保序消费
        acks: "1"
        compression-type: lz4
        send-timeout: 5s
        max-block-ms: 3000
        producer-properties:
          security.protocol: SASL_SSL
          sasl.mechanism: SCRAM-SHA-256
          sasl.jaas.config: "${KAFKA_SASL_JAAS_CONFIG}"
```

**方式二：零重复复用宿主 `spring.kafka.*` 配置**

```yaml
spring:
  kafka:
    bootstrap-servers: "10.0.0.11:9092,10.0.0.12:9092"
    security:
      protocol: PLAINTEXT

ateng:
  job:
    event:
      kafka:
        enabled: true
        reuse-host-properties: true   # 默认开启：未显式指定 bootstrap-servers 时自动复用 spring.kafka.*
        topic: "ateng.job.events"
```

#### 全量属性表（`ateng.job.event.kafka.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.event.kafka.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才激活（受全局 `ateng.job.enabled` 约束） |
| `ateng.job.event.kafka.reuse-host-properties` | `true` | 开启时自动经 Relaxed Binding 复用宿主 `spring.kafka(.producer).bootstrap-servers`、`security.protocol`、`ssl.*`（含 PEM 内联与 `file:` 本地路径解析）及 `properties.*`；按“顶层 → `producer` 级 → 插件 `producer-properties`”递增覆盖，自动协调 `kafka-clients` 3.x 幂等与超时约束 |
| `ateng.job.event.kafka.bootstrap-servers` | `""`（未复用宿主时必填） | Kafka Broker 地址列表（逗号分隔） |
| `ateng.job.event.kafka.topic` | `ateng.job.events` | 目标事件 Topic 名称（仅允许 `[a-zA-Z0-9._-]`，长度 ≤ 249） |
| `ateng.job.event.kafka.partition-key-strategy` | `DEFINITION_KEY` | 分区键策略：`DEFINITION_KEY`（按定义保序）、`EXECUTION_ID`（高并行散列）、`TENANT_ID`、`WORKER_GROUP`、`NONE` |
| `ateng.job.event.kafka.client-id` | `ateng-job-event-producer` | Kafka Producer `client.id` |
| `ateng.job.event.kafka.acks` | `1` | Broker 确认策略：`0` / `1` / `all` / `-1` |
| `ateng.job.event.kafka.compression-type` | `none` | 压缩算法：`none` / `gzip` / `snappy` / `lz4` / `zstd` |
| `ateng.job.event.kafka.send-timeout` | `5s` | 单条消息等待 Broker 确认超时上限 |
| `ateng.job.event.kafka.max-block-ms` | `3000` | Kafka 客户端 `max.block.ms` 元数据阻塞上限（`100..60000`ms，避免 Broker 断联触发默认 60s 阻塞） |
| `ateng.job.event.kafka.producer-properties` | `{}` | 透传给 `KafkaProducer` 的额外原生配置（SASL/SSL 密码类键在日志与 `toString()` 自动脱敏） |
| `ateng.job.event.kafka.included-events` | 全部 7 类事件 | 允许发布的事件类型白名单 |
| `ateng.job.event.kafka.queue-capacity` / `worker-threads` / `virtual-threads` | `1024` / `1` / 继承全局 | 共享异步背压基座的有界队列容量、后台派发线程数与虚拟线程开关 |
| `ateng.job.event.kafka.max-retries` / `retry-initial-backoff` / `retry-max-backoff` | `3` / `200ms` / `5s` | 瞬时网络/Broker 故障的指数退避重试上限与区间（非法 Topic / 鉴权拒绝 / 消息超限立即快速失败） |
| `ateng.job.event.kafka.shutdown-timeout` / `error-log-interval` | `5s` / `30s` | 优雅停机排空超时与限频降级告警日志间隔 |

#### 预期运行态消息形态与故障零影响隔离

```text
INFO  AtengJobKafkaEventAutoConfiguration -- 已启用 ateng-job Kafka 旁路事件插件 [bootstrapServers=10.0.0.11:9092, topic=ateng.job.events, keyStrategy=DEFINITION_KEY, acks=1, queueCapacity=1024]
```

- **Kafka Record 落盘形态**：
  - `key`：按 `partition-key-strategy` 提取（如 `billing-settle`）；
  - `headers`（UTF-8）：`ateng-job-event-type`、`ateng-job-tenant-id`、`ateng-job-worker-group`、`ateng-job-definition-key`、`ateng-job-execution-id`；
  - `value`：包含全部 13 个规范字段的标准紧凑 JSON，消费端可直接用 Jackson `ObjectMapper` 或 `DefaultJobJsonCodec` 反序列化为 `ExecutionEvent`；
- **Broker 宕机降级隔离与 Micrometer 软观测**：当 Kafka 集群不可达或网络分区时，核心引擎 `onEvent()` 始终微秒级非阻塞返回，数据库状态机与调度执行零延迟零异常；后台派发线程按有界 `max.block.ms` 与 `send-timeout` 感知失败并限频告警，与 Webhook 插件共用同一套 6 项 `ateng.job.event.*` 软桥接 Micrometer 指标（tag `channel="kafka"`，受 `ateng.job.metrics.enabled` 控制，且支持宿主自定义 `EventDeliveryMetrics` Bean 全局接管），Broker 恢复后自动恢复投递。

### 15. 零 DB 跨库执行端 Starter 与远程 `HttpJobClient`（`ateng-job-worker-spring-boot-starter`）

> **场景痛点**：在按微服务限界上下文分库部署的集群中，业务服务不允许直连调度中心数据库，也拒绝为任务调度开放双向入站端口或被 Netty/gRPC/JDBC 传递依赖污染，同时仍希望保留与嵌入式模式完全一致的 `@AtengJob` 声明方式、强类型 DTO JSON Schema 自动表单与 `JobClient` 编程管控能力。引入物理隔离的接缝一客户端包 **`ateng-job-worker-spring-boot-starter`**（零 `DataSource`、零 `ateng-job-storage-jdbc`、零 `spring-jdbc`、零 `io.netty`），即可仅凭单向出站 HTTP/HTTPS 无缝对接多副本 `ateng-job-server` 集群。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

> **适用范围说明**：本模块物理独立于 `ateng-job-plugins/`，不会经嵌入式 `ateng-job-spring-boot-starter` 隐式传递；在完全没有 `DataSource` 的纯 Spring Boot 微服务中直接引入即可启动，同时内置 `victools` 4.x 推导 `@AtengJob` DTO JSON Schema（Draft 2020-12）并在启动期上报至 `ateng-job-server` 按 DB-Wins 规则幂等建档。业务代码继续使用同一个 `io.github.atengk.job.spring.annotation.AtengJob` 注解与 `io.github.atengk.job.core.client.JobClient` 接口，嵌入式与跨库模式间零代码改动平滑切换。

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-worker-spring-boot-starter</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（零 `DataSource` 业务微服务接入双活 `ateng-job-server`）

```yaml
ateng:
  job:
    node-id: ${HOSTNAME:orders-worker-1}
    worker-group: orders
    virtual-threads: true                 # JDK 21/25 可选开启虚拟线程执行器
    remote:
      # 支持单 LB/Ingress 域名或逗号分隔多中心地址（自动轮询 + 失败节点短熔断切流）
      server-urls:
        - "https://hub1.internal:8080"
        - "https://hub2.internal:8080"
      long-poll-wait: 20s                 # 非阻塞长轮询上限（0s..30s，默认 20s）
      auth:
        mode: HMAC_SHA256                 # NONE（开发告警）/ STATIC_TOKEN / HMAC_SHA256（生产推荐）
        hmac:
          secret: "${ATENG_JOB_REMOTE_AUTH_HMAC_SECRET}"
          fixed-worker-group: orders      # 显式锁定签发工作组，严格匹配服务端按组密钥隔离
    worker:
      enabled: true                       # 设为 false 时自动切换为纯远程客户端模式（仅暴露 HttpJobClient）
      max-concurrency: 16
      shutdown-timeout: 20s
    log:
      mdc-bridge-enabled: false           # 按需设为 true，将业务 Service 普通 SLF4J 日志透明归口上报中心
```

#### 复制即用最小代码（同接口远程 `HttpJobClient` 编程管控）

```java
@Service
public class OrderScheduleFacade {

    private final JobClient jobClient; // 自动装配为 HttpJobClient，与 HttpPullTransport 共享连接池与多中心熔断器

    public OrderScheduleFacade(JobClient jobClient) {
        this.jobClient = jobClient;
    }

    public String scheduleOrderTimeout(String orderNo) {
        // 注意：跨库 HTTP 模式不参与本地数据库事务（无 TransactionalEnqueue 语义）；
        // 请在本地事务提交后回调中携带稳定 bizKey 执行幂等入队，支持 IGNORE_EXISTING / RESCHEDULE_IF_PENDING。
        return jobClient.enqueue(EnqueueRequest.builder("order-timeout-check")
                .params(Map.of("orderNo", orderNo))
                .delay(Duration.ofMinutes(30))
                .bizKey("order-timeout:" + orderNo)
                .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                .build());
    }
}
```

> **显式非同事务与平台治理边界**：
> - 跨库 `HttpJobClient` 通过单向 HTTP 调用 `ateng-job-server` 的 `/internal/worker/client/*` 端点写入独立调度库，**不具备本地数据库同事务原子提交/回滚（`TransactionalEnqueue`）语义**；若 `enqueue()`、`triggerDefinition()` 或 `rerunExecution()` 遇发包后读超时或网关异常，系统绝不静默切流重发导致双写，并在异常消息中显式提醒依托稳定 `bizKey` 幂等重试或通过 `findExecution()` 核对落库状态；
> - 平台/租户级排除日历（`ExclusionCalendar`）归属中心侧控制面（`/ateng-job/api/v1/calendars`）统一治理，防单工作组凭证越权修改全局日历；在 `HttpJobClient` 上直接调用日历 CRUD/查询方法会显式抛出 `UnsupportedOperationException`（绝不静默返空），定义配置绑定 `calendarKey` 与 `previewCron(..., calendarKey)` 均完全支持。

#### 全量属性表（`ateng.job.remote.*` 与复用通用项）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.enabled` | `true` | 总开关；设为 `false` 彻底关闭远程 Worker 与 `HttpJobClient` 自动装配（直接短路并跳过 `ateng.job.mode` 校验） |
| `ateng.job.mode` | `auto` | 自动装配运行模式（环境变量 `ATENG_JOB_MODE`，`auto` / `embedded` / `remote`）。双 Starter 同类路径脚手架中设为 `remote` 可在持有宿主 `DataSource` 与 WebMVC 时强制退让嵌入式 Starter 与官方服务端插件；单引 Worker Starter 误设为 `embedded` 时启动期快速失败 |
| `ateng.job.node-id` / `worker-group` / `virtual-threads` | 自动防撞派生 / `default` / `false` | 节点标识（Web 固定端口默认 `<workerGroup>@<host>:<port>`，非 Web/随机端口回落短随机后缀）、默认归属 `WorkerGroup`（`@AtengJob` 留空自动继承）与 JDK 21+ 虚拟线程开关 |
| `ateng.job.remote.server-urls` | `[]`（必填） | `ateng-job-server` 地址列表（支持 YAML 列表或逗号分隔环境变量 `ATENG_JOB_REMOTE_SERVER_URLS`，仅允许 `http`/`https`，严禁内嵌凭据、查询串或控制字符） |
| `ateng.job.remote.long-poll-wait` | `20s` | `/internal/worker/claim` 非阻塞长轮询挂起上限（`0s..30s`，超限启动快速失败） |
| `ateng.job.remote.connect-timeout` / `request-timeout` | `5s` / `10s` | HTTP 建连超时与单次非长轮询请求超时 |
| `ateng.job.remote.max-retries` | `3` | 幂等上报与只读查询遇网络异常、`408`/`429`/`5xx` 时的最大退避重试次数（`0..3`） |
| `ateng.job.remote.retry-initial-backoff` / `retry-max-backoff` | `100ms` / `2s` | 指数退避重试初始间隔与封顶上限 |
| `ateng.job.remote.circuit-breaker-failure-threshold` / `circuit-breaker-open-duration` | `2` / `10s` | 多中心连续失败短熔断阈值与熔断窗口（窗口内自动切流至健康中心节点） |
| `ateng.job.remote.gzip-logs-enabled` / `gzip-min-bytes` | `true` / `512` | 批量执行日志达到字节阈值时透明开启 `Content-Encoding: gzip` 压缩上报 |
| `ateng.job.remote.fail-fast-on-startup-register` | `false` | 纯远程 Worker 启动期上报 `JobHandler` 元数据失败时是否阻断宿主进程启动（环境变量 `ATENG_JOB_REMOTE_FAIL_FAST_ON_STARTUP_REGISTER`）。默认 `false`：本地元数据校验错误仍始终快速失败，远端网络/5xx（`WARN`）或 401/403 等确定性拒绝（`ERROR`）均放行启动并按 `WorkerGroup` 在心跳探活恢复后自动补偿建档（连续 4xx 按指数退避限频）；设为 `true` 时任意远端注册失败均在启动期快速失败 |
| `ateng.job.remote.auth.mode` | `NONE` | 独立机器鉴权模式：`NONE`（启动强告警）、`STATIC_TOKEN`、`HMAC_SHA256`（生产推荐） |
| `ateng.job.remote.auth.static-token` | `""` | `STATIC_TOKEN` 模式下必填机器 Bearer 令牌（日志与 `toString()` 严格脱敏） |
| `ateng.job.remote.auth.hmac.secret` / `global-secret` | `""` | 单密钥或全局回退 `HMAC_SHA256` 密钥（二者不可同时配置为不同值） |
| `ateng.job.remote.auth.hmac.group-secrets.<group>` | `{}` | 按 `WorkerGroup` 维度隔离的专属 HMAC 密钥映射 |
| `ateng.job.remote.auth.hmac.fixed-worker-group` | `""` | 可选显式锁定 `X-Ateng-Worker-Group` 签发头，防跨组漂移 |
| `ateng.job.worker.*` / `log.*` / `metrics.*` | 同第 2、4 节 | 复用 `enabled`、`max-concurrency`、`lease-duration`、`heartbeat-interval`、`shutdown-timeout`、`fatal-exceptions`、`log.batch-size`、`log.mdc-bridge-enabled` 与 `metrics.enabled` |
| `ateng.job.http-job.*` | 同第 8 节 | 支持在零 DB 远程 Worker 中按需启用内置 `HttpJob`（`ateng.http`），与主 Starter 共享 100% 同构的 `worker-group`、`ssrf.*` 与 `env.allowed-prefixes`（默认仅放行 `ATENG_JOB_HTTP_SECRET_`）配置；推荐生产环境由零数据库密码、零根令牌的独立远程 Worker 专职承载 `ateng.http` 出网流量 |

#### 预期运行态诊断日志与安全隔离形态

```text
INFO  AtengJobWorkerStartupDiagnosticReporter -- [AtengJob][Worker] 零 DB 跨库执行端启动完成诊断摘要: mode=REMOTE_HTTP_PULL, runMode=REMOTE(configured=auto), nodeId=orders-worker-1, workerGroup=orders, serverUrls=[https://hub1.internal:8080, https://hub2.internal:8080], authMode=HMAC_SHA256, registeredHandlers=3, registrationStatus=REGISTERED, maxConcurrency=16, longPollWait=PT20S, virtualThreads=true, gzipLogs=true, note=跨库 HttpJobClient 为显式非同事务调用（如需本地同事务入队请配合 bizKey 事务提交后补偿或切换同库嵌入式 Starter）
```

- **自动上报、DB-Wins 与冷启动容错补报**：启动期自动提取本地 `@AtengJob` 与 `JobHandler` Bean 的强类型 DTO JSON Schema（含 Jackson 与 Jakarta Validation 注解）并经 `POST /internal/worker/handlers/register` 上报建档，重启绝不覆盖控制台运维修改；当 `ateng-job-server` 处于冷启动竞态或短暂离线且默认 `fail-fast-on-startup-register=false` 时，宿主业务服务正常启动并在诊断摘要输出 `registrationStatus=DEFERRED_PENDING_RETRY(pendingGroups=[...])`，待后续节点心跳恢复连通后自动按 `WorkerGroup` 幂等补报；
- **同接口远程管控与精准异常还原**：`HttpJobClient` 完整支持 `enqueue`（含 `IGNORE_EXISTING` / `RESCHEDULE_IF_PENDING`）、`cancelByBizKey`、`cancelById`、`findExecution`、`isExecutionActive`、`queryLogs`、`createDefinition` / `updateDefinition` / `saveOrUpdateDefinition` / `enableDefinition` / `disableDefinition` / `deleteDefinition`、`triggerDefinition`、`rerunExecution`、`rollbackDefinition`、`previewCron` 与节点查询；服务端 `400`/`404`/`409` 自动还原为 `JobValidationException` / `JobResourceNotFoundException` / `JobConflictException`；
- **`WorkerGroup` 级越权硬拦截**：在 `HMAC_SHA256` 模式下，中心侧对 `/internal/worker/*` 与 `/internal/worker/client/*` 全部端点核验目标定义、执行实例与节点归属工作组，越权跨组访问立即返回 `403 WORKER_GROUP_FORBIDDEN`；列表查询自动按当前授权工作组过滤。
- **双中心高可用切流与优雅停机**：任一 `ateng-job-server` 停机或返回 5xx 时，共享的 `HubEndpointRouter` 触发短熔断，使 `HttpJobClient` 与远程执行循环同步无缝切流至存活中心；业务微服务停机时由 `SmartLifecycle` 先排空在途任务并主动调用 `/internal/worker/node/deregister` 注销为 `OFFLINE`。

### 16. RabbitMQ 旁路事件插件（`ateng-job-plugin-event-rabbitmq`）

> **场景痛点**：采用 RabbitMQ 作为企业事件总线的业务系统希望按租户、工作组与事件类型路由任务终态和告警通知（例如 Topic Exchange 通配符订阅），同时严禁把 RabbitMQ 拉入调度派发主链路，也不希望因 Broker 停服阻塞数据库终态落库。引入物理隔离的接缝四插件 **`ateng-job-plugin-event-rabbitmq`**（仅依赖官方纯 Java `com.rabbitmq:amqp-client`，按 Apache-2.0 协议消费，零 Spring AMQP 重型全家桶、零 Netty），即可复用共享有界异步队列与背压降级基座完成单向事件广播。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-event-rabbitmq</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（支持自动复用宿主 `spring.rabbitmq.*`）

```yaml
ateng:
  job:
    event:
      rabbitmq:
        enabled: true
        # 未显式配置连接项且 reuse-host-properties=true 时，自动复用宿主 spring.rabbitmq.*（含 addresses/host/port/virtual-host/username/password/ssl.enabled）
        host: "${RABBITMQ_HOST:127.0.0.1}"
        port: 5672
        virtual-host: "/"
        username: "${RABBITMQ_USERNAME:guest}"
        password: "${RABBITMQ_PASSWORD}"
        exchange: "ateng.job.events"
        exchange-type: "topic"
        declare-exchange: true
        # 支持 {tenantId} / {workerGroup} / {eventType} / {definitionKey} 占位符，动态段中的 '.'/'*'/'#' 自动清洗为 '_'
        routing-key-template: "ateng.job.{tenantId}.{workerGroup}.{eventType}"
        persistent: true                  # true -> AMQP deliveryMode=2（持久化），false -> 1
        publisher-confirms: true          # 等待 Broker 有界确认（publish-confirm-timeout=5s）
```

#### 全量属性表（`ateng.job.event.rabbitmq.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.event.rabbitmq.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才激活（受全局 `ateng.job.enabled` 约束） |
| `ateng.job.event.rabbitmq.reuse-host-properties` | `true` | 开启时自动经 Relaxed Binding 复用宿主 `spring.rabbitmq.*`（`addresses` / `host` / `port` / `virtual-host` / `username` / `password` / `ssl.enabled`）；插件显式项始终覆盖宿主同名项 |
| `ateng.job.event.rabbitmq.uri` | `""` | 可选标准 `amqp://` 或 `amqps://` URI（非空时优先于独立 `host`/`port`；日志与 `toString()` 自动掩码内嵌凭据） |
| `ateng.job.event.rabbitmq.host` / `port` / `virtual-host` | `localhost` / `5672` / `/` | RabbitMQ 连接地址、端口与 Virtual Host |
| `ateng.job.event.rabbitmq.username` / `password` / `ssl-enabled` | `guest` / `guest` / `false` | 认证凭据与 TLS/SSL 加密开关（凭据在日志与 `toString()` 自动脱敏） |
| `ateng.job.event.rabbitmq.exchange` / `exchange-type` | `ateng.job.events` / `topic` | 目标交换机名称（允许显式空串指向 AMQP 默认交换机）与类型（`topic` / `direct` / `fanout` / `headers`） |
| `ateng.job.event.rabbitmq.declare-exchange` | `true` | 首次建连时是否幂等声明持久化交换机（受限只读发布账号可设为 `false`） |
| `ateng.job.event.rabbitmq.routing-key-template` | `ateng.job.{tenantId}.{workerGroup}.{eventType}` | Routing Key 模板（编译期校验未知占位符与语法，渲染期清洗通配符并按 AMQP 255 UTF-8 字节上限安全截断） |
| `ateng.job.event.rabbitmq.persistent` / `publisher-confirms` | `true` / `true` | 消息持久化开关（`deliveryMode=2/1`）与 Publisher Confirm 有界确认 |
| `ateng.job.event.rabbitmq.connect-timeout` / `handshake-timeout` / `publish-confirm-timeout` | `5s` / `5s` / `5s` | TCP 建连、AMQP 握手与单次 Publisher Confirm 超时上限 |
| `ateng.job.event.rabbitmq.requested-heartbeat-seconds` | `30` | AMQP 心跳秒数（`0..3600`） |
| `ateng.job.event.rabbitmq.included-events` | 全部 7 类事件 | 允许发布的事件类型白名单 |
| `ateng.job.event.rabbitmq.queue-capacity` / `worker-threads` / `virtual-threads` | `1024` / `1` / 继承全局 | 共享异步背压基座的有界队列容量、后台派发线程数与虚拟线程开关（零 `synchronized`） |
| `ateng.job.event.rabbitmq.max-retries` / `retry-initial-backoff` / `retry-max-backoff` | `3` / `200ms` / `5s` | 瞬时网络/Broker 故障指数退避重试参数（认证拒绝、`403 ACCESS_REFUSED`、`404 NOT_FOUND`、`406 PRECONDITION_FAILED` 立即快速失败） |
| `ateng.job.event.rabbitmq.shutdown-timeout` / `error-log-interval` | `5s` / `30s` | 优雅停机排空超时与限频降级告警日志间隔 |

#### 预期运行态消息形态与故障零影响隔离

```text
INFO  AtengJobRabbitMqEventAutoConfiguration -- 已启用 ateng-job RabbitMQ 旁路事件插件 [endpoint=amqp://127.0.0.1:5672/, exchange=ateng.job.events, exchangeType=topic, routingKeyTemplate=ateng.job.{tenantId}.{workerGroup}.{eventType}, persistent=true, queueCapacity=1024]
```

- **AMQP 消息落盘形态**：
  - `exchange`：`ateng.job.events`（`topic`）；
  - `routingKey`：按模板渲染（如 `ateng.job.default.orders.ALERT_TRIGGERED`，下游可灵活绑定 `ateng.job.#` 或 `ateng.job.*.orders.ALERT_*`）；
  - `properties`：`contentType=application/json`、`contentEncoding=UTF-8`、`deliveryMode=2`（持久化开启时）、`appId=ateng-job`，并携带 `ateng-job-event-type`、`ateng-job-tenant-id`、`ateng-job-worker-group`、`ateng-job-definition-key`、`ateng-job-execution-id` 五项 Headers；
  - `body`：包含 13 个规范字段的 UTF-8 JSON，可直接反序列化为 `ExecutionEvent`；
- **Broker 停服零阻塞降级**：采用后台懒建连与失败自动重建机制，RabbitMQ 宕机或未启动时不影响宿主应用启动与任务调度执行；事件通道按有界超时失败并上报 6 项 `ateng.job.event.*` Micrometer 指标（`channel="rabbitmq"`）。

### 17. Apache RocketMQ 5.x 旁路事件插件（`ateng-job-plugin-event-rocketmq`）

> **场景痛点**：使用 Apache RocketMQ 5.x 的云原生或企业级业务集群希望将任务终态与三阶防风暴告警单向广播至 RocketMQ Topic，按事件类型 Tag 订阅分流并按 `executionId` 检索轨迹，同时严守零黑名单依赖暴露红线（拒绝引入传递 Netty/Commons 的传统 4.x Remoting 客户端）。引入物理隔离的接缝四插件 **`ateng-job-plugin-event-rocketmq`**（基于 Apache-2.0 **RocketMQ 5.x 官方 Shaded 客户端 `org.apache.rocketmq:rocketmq-client-java`**，其内部 Guava/gRPC/Netty/Protobuf 均已重定位至 `org.apache.rocketmq.shaded.*`），即可在零黑名单暴露的前提下完成单向异步事件广播。

> **版本兼容重要提示（ADR-0010）**：`ateng-job-plugin-event-rocketmq` 面向 **Apache RocketMQ 5.x Proxy gRPC 协议**（默认端口 `8081`），**不直连 RocketMQ 4.x NameServer（`9876`）**。请提前在 RocketMQ 5.x 集群中将目标 Topic 创建为 `NORMAL` 消息类型（例如 `mqadmin updateTopic -t ateng-job-events -a +message.type=NORMAL`）；如您的基础设施仅部署了 RocketMQ 4.x，可通过官方 5.x Proxy 无缝代理或改用 `ateng-job-plugin-event-webhook`。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-event-rocketmq</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（对接 RocketMQ 5.x Proxy）

```yaml
ateng:
  job:
    event:
      rocketmq:
        enabled: true
        # RocketMQ 5.x Proxy gRPC 地址（必填，无协议前缀，多节点用分号 ';' 分隔；不直连 4.x NameServer）
        endpoints: "${ROCKETMQ_PROXY_ENDPOINTS:127.0.0.1:8081}"
        topic: "ateng-job-events"
        namespace: ""                     # 可选 5.x Namespace
        ssl-enabled: false                # 公网/云托管 RocketMQ 5.x 请设为 true
        # 可选静态会话凭据（成对配置，日志与 toString() 自动脱敏）
        access-key: "${ROCKETMQ_ACCESS_KEY:}"
        secret-key: "${ROCKETMQ_SECRET_KEY:}"
        tag-prefix: ""                    # 可选统一 Tag 前缀；留空时直接映射为 ExecutionEventType 名称
        tag-mappings:
          ALERT_TRIGGERED: "ALERT_TRIGGERED"
```

#### 全量属性表（`ateng.job.event.rocketmq.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.event.rocketmq.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才激活（受全局 `ateng.job.enabled` 约束） |
| `ateng.job.event.rocketmq.endpoints` | `""`（启用时必填） | RocketMQ 5.x Proxy gRPC 地址（`host:port` 或分号 `;` 分隔多地址，不支持协议前缀与 4.x NameServer） |
| `ateng.job.event.rocketmq.topic` | `ateng-job-events` | 目标 `NORMAL` 类型 Topic 名称（仅允许 `[%|a-zA-Z0-9_-]`，长度 `1..127`，不含点号 `.`） |
| `ateng.job.event.rocketmq.namespace` | `""` | 可选 RocketMQ 5.x 命名空间 |
| `ateng.job.event.rocketmq.ssl-enabled` | `false` | 是否启用 gRPC TLS/SSL 加密传输 |
| `ateng.job.event.rocketmq.access-key` / `secret-key` | `""` / `""` | 可选静态会话认证凭据（须成对配置或同时留空，日志与 `toString()` 自动脱敏） |
| `ateng.job.event.rocketmq.request-timeout` / `send-timeout` | `5s` / `5s` | 5.x Proxy 单次 gRPC 请求超时与单条消息发送确认等待上限 |
| `ateng.job.event.rocketmq.tag-prefix` | `""` | 可选消息 Tag 统一前缀（默认空，事件类型直接映射为对应枚举名） |
| `ateng.job.event.rocketmq.tag-mappings` | `{}` | 按 `ExecutionEventType` 覆盖的自定义 Tag 映射（优先级高于 `tag-prefix`，禁止包含 `||`、`*` 与空白） |
| `ateng.job.event.rocketmq.included-events` | 全部 7 类事件 | 允许发布的事件类型白名单 |
| `ateng.job.event.rocketmq.queue-capacity` / `worker-threads` / `virtual-threads` | `1024` / `1` / 继承全局 | 共享异步背压基座的有界队列容量、后台派发线程数与虚拟线程开关（JDK 21+ 同步开启客户端虚拟线程支持） |
| `ateng.job.event.rocketmq.max-retries` / `retry-initial-backoff` / `retry-max-backoff` | `3` / `200ms` / `5s` | 瞬时网络/Proxy 不可用时的指数退避重试参数（`401`/`403` 鉴权拒绝、`BadRequest`、`PayloadTooLarge` 立即快速失败） |
| `ateng.job.event.rocketmq.shutdown-timeout` / `error-log-interval` | `5s` / `30s` | 优雅停机排空超时与限频降级告警日志间隔 |

#### 预期运行态消息形态与故障零影响隔离

```text
INFO  AtengJobRocketMqEventAutoConfiguration -- 已启用 ateng-job RocketMQ 5.x 旁路事件插件 [endpoints=127.0.0.1:8081, topic=ateng-job-events, namespace=, sslEnabled=false, credentialsConfigured=false, queueCapacity=1024]
```

- **RocketMQ 5.x 消息落盘形态**：
  - `topic`：`ateng-job-events`（`NORMAL`）；
  - `tag`：按 `tag-mappings` / `tag-prefix` 映射（如 `ALERT_TRIGGERED`、`EXECUTION_SUCCEEDED`），支持下游消费者按 Tag 服务端过滤；
  - `keys`：自动绑定 `executionId`，支持在 RocketMQ Dashboard 按执行实例 ID 秒级检索消息轨迹；
  - `properties`：携带 `ateng-job-event-type`、`ateng-job-tenant-id`、`ateng-job-worker-group`、`ateng-job-definition-key`、`ateng-job-execution-id` 五项标准用户属性；
  - `body`：包含 13 个规范字段的 UTF-8 JSON，可直接反序列化为 `ExecutionEvent`；
- **Proxy 停服零阻塞降级**：Producer 延迟至后台派发线程首次发送时按 `maxStartupAttempts=1` 懒建连，RocketMQ 5.x 停服或网络分区时绝不阻断宿主启动与核心调度状态机，退避失败与队列满丢弃统一通过 6 项 `ateng.job.event.*` Micrometer 指标（`channel="rocketmq"`）暴露可观测信号。

### 18. `cel-java` 沙箱高级表达式插件（`ateng-job-plugin-expr-cel`）

> **场景痛点**：当工作流 `WorkflowDag` 的 `CONDITION` 节点需要跨节点产出执行复杂算术、集合推导（`all`/`exists`/`filter`/`map`）或线性时间正则组合判定，但又严禁引入存在 RCE 反射风险的脚本引擎或向核心层/默认 Starter 泄漏 Guava/Protobuf/ANTLR4 依赖时，按需引入物理隔离的 **`ateng-job-plugin-expr-cel`** 插件（Apache-2.0 `dev.cel:cel`）即可启用纯确定性沙箱 `CEL` 表达式引擎，并经由 `/bootstrap` 动态暴露 `capabilities.celExpression` 能力标志。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-expr-cel</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置与 `CONDITION` 分支示例

```yaml
ateng:
  job:
    expr:
      cel:
        enabled: true
        max-expression-length: 4096
        max-ast-depth: 32
        max-comprehension-nesting: 2
        max-comprehension-iterations: 1000
        max-evaluation-steps: 2000
        max-compile-cache-size: 1024
```

```json
{
  "id": "route",
  "type": "CONDITION",
  "matchMode": "FIRST_MATCH",
  "defaultTargetNodeId": "fallback",
  "branches": [
    {
      "name": "vip-cel-branch",
      "expressionType": "CEL",
      "expression": "workflow.input.region.startsWith('cn-') && double(workflow.input.amount) * 0.85 >= 1000.0 && nodes.score.status == 'SUCCEEDED' && nodes.score.output.items.exists(it, it.price > 500.0)",
      "targetNodeId": "vip"
    }
  ]
}
```

> **CEL 数值运算提示**：比较运算符原生支持整数与浮点异构比较（如 `nodes.score.output.riskScore < 20`）；涉及跨类型算术运算（如 `int64 * double`）须遵循 CEL 强类型规范显式转换（如 `double(workflow.input.amount) * 0.85`）。

#### 全量属性表（`ateng.job.expr.cel.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.expr.cel.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true`（或环境变量 `ATENG_JOB_EXPR_CEL_ENABLED=true`）才激活（受全局 `ateng.job.enabled` 约束） |
| `ateng.job.expr.cel.max-expression-length` | `4096` | 单条 CEL 表达式最大字符数（Unicode 码点上限，范围 `16..65536`） |
| `ateng.job.expr.cel.max-parse-recursion-depth` | `32` | 语法解析阶段允许的最大递归深度（范围 `4..128`） |
| `ateng.job.expr.cel.max-ast-depth` | `32` | 编译后 AST 允许的最大树深（范围 `4..128`） |
| `ateng.job.expr.cel.max-ast-node-count` | `256` | 单条表达式允许的最大解析 AST 节点数（范围 `16..4096`） |
| `ateng.job.expr.cel.max-comprehension-nesting` | `2` | 推导宏（`all`/`exists`/`filter`/`map`）最大嵌套层数（范围 `0..4`），保存期静态阻断高次笛卡尔积爆炸 |
| `ateng.job.expr.cel.max-comprehension-iterations` | `1000` | 单次求值允许的推导宏累计最大迭代次数（范围 `1..100000`），超限运行期即时中止 |
| `ateng.job.expr.cel.max-evaluation-steps` | `2000` | 单次求值允许的最大子表达式求值步数预算（范围 `10..500000`），超限运行期毫秒级熔断 |
| `ateng.job.expr.cel.max-regex-program-size` | `1000` | RE2/J 线性正则引擎编译程序规模上限（范围 `64..10000`） |
| `ateng.job.expr.cel.max-compile-cache-size` | `1024` | 已编译 CEL 程序的有界 LRU 缓存容量（范围 `16..65536`，由 `ReentrantLock` 保护，JDK 21/25 虚拟线程零 Pinning） |

#### 预期控制面回执与沙箱拦截形态

- **启动诊断日志与 `/bootstrap` 能力发现**：启用后输出 `已启用 ateng-job cel-java 沙箱表达式插件 [...]`，控制面 `GET /ateng-job/api/v1/bootstrap` 返回：

```json
{
  "capabilities": {
    "celExpression": true
  }
}
```

- **未装配或关闭插件的快速失败契约**：`GET /bootstrap` 返回 `capabilities.celExpression = false`；保存或预校验含 `CEL` 分支的工作流立即返回 HTTP `400` 且 `code = "EXPRESSION_ENGINE_UNAVAILABLE"`；若调度节点在关闭插件状态下推进既有含 `CEL` 条件的工作流运行实例，该 `CONDITION` 节点与 `WorkflowRun` 同样立即失败并记录 `errorCode = "EXPRESSION_ENGINE_UNAVAILABLE"`。
- **纵深沙箱安全拦截**：仅声明只读 `workflow`（`runId`/`key`/`tenantId`/`input`）与 `nodes`（`<nodeId>: { status, output, errorCode }`），任何非法语法、非布尔静态返回、非法正则、未注册外部函数（如 `exec()`/`readFile()`）或 Java 反射路径（如 `workflow.getClass()`）均在保存期返回 `400 WORKFLOW_INVALID_CONDITION`；运行期超出推导迭代或步数上限时即时中止求值并将节点失败收敛为 `WORKFLOW_INVALID_CONDITION`。

### 19. Elasticsearch / OpenSearch 纯 JDK 日志与全文检索插件（`ateng-job-plugin-log-es`）

> **场景痛点**：团队已有 Elasticsearch 8.x/9.x 或 OpenSearch 2.x/3.x 集群，既希望将高频任务执行日志彻底剥离出关系型主库（零 JDBC 热表双写）并支持跨 `JobExecution` 全文关键词定位故障，又拒绝引入会携带重型传递依赖或与 OpenSearch 协议头互斥的官方重型 SDK。按需引入物理隔离的 **`ateng-job-plugin-log-es`**（纯 JDK 17 `java.net.http.HttpClient`，零第三方 ES/OpenSearch/HTTP/JSON SDK），一套代码同时原生双兼容 Elasticsearch 8/9 与 OpenSearch 2/3。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-log-es</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（含可选自定义 TLS `EsSslContextProvider`）

```yaml
ateng:
  job:
    log:
      es:
        enabled: true
        endpoints:
          - "https://es-node-1.internal:9200"
          - "https://es-node-2.internal:9200"
        auth-mode: API_KEY                    # NONE / BASIC / API_KEY / BEARER
        api-key: "${ES_API_KEY:YOUR_ENCODED_API_KEY}"
        index-prefix: ateng-job-logs
        index-rollover-mode: DAILY            # DAILY（按 UTC 日切分）或 NONE（固定静态索引 / 普通 ILM/ISM 写入别名）
        auto-create-template: true
        gzip-enabled: true
        queue-capacity: 10000
        bulk-batch-size: 500
        bulk-flush-interval: 500ms
```

```java
// 如需自签 CA / mTLS 双向认证，声明专用 EsSslContextProvider Bean 即可（绝不误捕获宿主其他 SSLContext）
@Bean
EsSslContextProvider esSslContextProvider() throws Exception {
    SSLContext customContext = buildCustomSslContext();
    return () -> customContext;
}
```

#### 全量属性表（`ateng.job.log.es.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.log.es.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才激活（与 Loki/S3/ClickHouse 外置日志插件启动期互斥拦截） |
| `ateng.job.log.es.endpoint` / `endpoints` | `http://127.0.0.1:9200` | 单节点地址或多节点轮询列表（`endpoints` 非空时优先，仅允许 `http`/`https`，严禁内嵌凭据或查询串） |
| `ateng.job.log.es.auth-mode` | `NONE` | HTTP 鉴权模式：`NONE`、`BASIC`、`API_KEY`、`BEARER` |
| `ateng.job.log.es.username` / `password` | `""` | `BASIC` 模式凭据（日志与 `toString()` 严格脱敏） |
| `ateng.job.log.es.api-key` / `api-key-id` / `api-key-secret` | `""` | `API_KEY` 模式已编码密钥或 `id`/`secret` 凭据对（自动 Base64 编码为 `Authorization: ApiKey <encoded>`） |
| `ateng.job.log.es.bearer-token` | `""` | `BEARER` 模式令牌（`Authorization: Bearer <token>`） |
| `ateng.job.log.es.index-prefix` / `index-rollover-mode` | `ateng-job-logs` / `DAILY` | 索引前缀与滚动模式：`DAILY` 写 `<prefix>-yyyy.MM.dd` 查 `<prefix>-*`；`NONE` 固定读写 `<prefix>` |
| `ateng.job.log.es.auto-create-template` / `template-name` | `true` / `<prefix>-template` | 首次刷写前是否幂等初始化 `PUT /_index_template/{name}`（同时兼容 ES 8/9 与 OpenSearch 2/3） |
| `ateng.job.log.es.number-of-shards` / `number-of-replicas` | `1` / `0` | 自动初始化模板的默认主分片数与副本分片数 |
| `ateng.job.log.es.default-worker-group` | `default` | 无法解析执行元数据时兜底写入文档的 `worker_group` 字段 |
| `ateng.job.log.es.gzip-enabled` / `refresh-on-flush` | `true` / `true` | `_bulk` 请求体 GZIP 压缩开关与 `refresh=wait_for` 近实时可见性开关 |
| `ateng.job.log.es.queue-capacity` / `bulk-batch-size` / `bulk-flush-interval` | `10000` / `500` / `500ms` | 异步批刷有界内存队列容量、单次 `_bulk` 最大条数与微批定时刷盘间隔 |
| `ateng.job.log.es.connect-timeout` / `request-timeout` | `5s` / `10s` | HTTP 建连超时与单次 `_bulk`/`_search` 请求超时 |
| `ateng.job.log.es.max-bulk-retries` / `retry-initial-backoff` | `3` / `100ms` | `_bulk` 遇网络异常、429 或 5xx（含部分条目 429/5xx）时的有限次指数退避重试参数 |
| `ateng.job.log.es.shutdown-flush-timeout` | `5s` | 停机关闭阶段优雅排空剩余缓冲日志的最长等待时长 |
| `ateng.job.log.es.max-lines-per-execution` | `50000` | 单次 `JobExecution` 业务日志软上限（超限时追加唯一一条 `SYSTEM` 截断提示） |
| `ateng.job.log.es.max-query-batch-size` / `max-search-window` | `1000` / `10000` | 单次 `search_after` 内部拉取批上限与跨执行全文检索允许的最大分页深度窗口 |
| `ateng.job.log.es.tail-poll-interval` / `tail-batch-size` / `terminal-drain-delay` | `300ms` / `200` / `200ms` | 实时 `tail` 短轮询周期、单批回调条数与探测终态后的尾批排空宽限时长 |
| `ateng.job.log.es.virtual-threads` | 继承全局 | 后台刷写与尾看线程是否使用 JDK 21+ 虚拟线程（全链路零 `synchronized`） |

#### 预期落盘索引形态与可观测降级指标

- **索引文档与幂等键**：每条日志以 `<executionId>:<attempt>:<seq>` 为幂等 `_id` 写入目标索引，文档包含 `execution_id`、`tenant_id`、`definition_key`、`worker_group`、`attempt`、`seq`、`level`、`logged_at` 与全文索引字段 `message`，关系数据库 `ateng_job_execution_log` 保持零写入；
- **运维自建模板与刷新权衡提示**：`NONE` 模式使用 `_bulk` 的 `index` 操作与 `logged_at` 字段，适用于固定静态索引或普通 ILM/ISM 写入别名（不直接适配强制 `create` + `@timestamp` 的原生 Data Stream）；若关闭 `auto-create-template` 由运维手动维护索引模板，须将 `execution_id`、`tenant_id`、`definition_key`、`worker_group`、`level` 显式映射为 `keyword`（防止动态映射为 `text` 导致精确过滤查空）；超高吞吐写入场景可按需关闭 `refresh-on-flush=false`，换取更高批刷吞吐（常规检索延迟由集群 `refresh_interval` 决定，任务终态 `tail` 排空仍会自动补刷索引保证不丢尾行）；
- **Micrometer 降级与批刷指标**（宿主存在 `MeterRegistry` 时自动暴露）：`ateng.job.log.es.queue.size`、`ateng.job.log.es.enqueued`、`ateng.job.log.es.flushed`、`ateng.job.log.es.retried`、`ateng.job.log.es.failed`、`ateng.job.log.es.dropped`、`ateng.job.log.es.truncated` 与 `ateng.job.log.es.bulk.duration`。

### 20. ClickHouse 纯 JDK 列存日志与全文检索插件（`ateng-job-plugin-log-clickhouse`）

> **场景痛点**：单日产生数千万至上亿行结构化任务日志的批处理或数仓平台，既希望依托 ClickHouse `MergeTree` 列存高压缩与表级 `TTL` 大幅压降长期存储成本、彻底剥离关系主库日志写入（零 JDBC 热表双写）并支持跨 `JobExecution` 检索，又拒绝引入会携带 Apache HttpClient/LZ4/Netty 重传递依赖的第三方 ClickHouse SDK。按需引入物理隔离的 **`ateng-job-plugin-log-clickhouse`**（纯 JDK 17 `java.net.http.HttpClient`，零第三方客户端依赖），即可通过原生 HTTP 接口实现 GZIP 批量写入、`param_*` 参数化防 SQL 注入检索与近实时 `tail`。

#### 最小依赖引入（Maven，物理隔离按需声明，版本由 `ateng-job-bom` 托管）

```xml
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-plugin-log-clickhouse</artifactId>
  <!-- 版本由 ateng-job-bom 统一托管；未导入 BOM 时请显式填写 <version> -->
</dependency>
```

#### 复制即用最小配置（含可选自定义 TLS `ClickHouseSslContextProvider`）

```yaml
ateng:
  job:
    log:
      clickhouse:
        enabled: true
        endpoints:
          - "https://ch-node-1.internal:8443"
          - "https://ch-node-2.internal:8443"
        auth-mode: CLICKHOUSE_KEY             # NONE / BASIC / CLICKHOUSE_KEY（X-ClickHouse-User + X-ClickHouse-Key）
        username: "${CLICKHOUSE_USER:default}"
        clickhouse-key: "${CLICKHOUSE_PASSWORD:YOUR_CLICKHOUSE_KEY}"
        database: default
        table: ateng_job_execution_log
        auto-create-table: true
        ttl-days: 30                          # 0 表示禁用自动 TTL 删除
        tenant-partition-buckets: 16
        gzip-enabled: true
        queue-capacity: 10000
        bulk-batch-size: 500
        bulk-flush-interval: 500ms
```

```java
// 如需自签 CA / mTLS 双向认证，声明专用 ClickHouseSslContextProvider Bean 即可（绝不误捕获宿主其他 SSLContext）
@Bean
ClickHouseSslContextProvider clickHouseSslContextProvider() throws Exception {
    SSLContext customContext = buildCustomSslContext();
    return () -> customContext;
}
```

#### 全量属性表（`ateng.job.log.clickhouse.*`）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `ateng.job.log.clickhouse.enabled` | `false` | 插件总开关；默认关闭，须显式设为 `true` 才激活（与 Loki/S3/ES 外置日志插件启动期互斥拦截） |
| `ateng.job.log.clickhouse.endpoint` / `endpoints` | `http://127.0.0.1:8123` | 单节点地址或多节点轮询列表（`endpoints` 非空时优先，仅允许 `http`/`https`，严禁内嵌凭据或查询串） |
| `ateng.job.log.clickhouse.auth-mode` | `NONE` | HTTP 鉴权模式：`NONE`、`BASIC`（`Authorization: Basic`）、`CLICKHOUSE_KEY`（`X-ClickHouse-User` + `X-ClickHouse-Key`） |
| `ateng.job.log.clickhouse.username` / `password` | `""` | `BASIC` 模式凭据；`username` 亦作为 `CLICKHOUSE_KEY` 模式的 `X-ClickHouse-User`（日志与 `toString()` 严格脱敏） |
| `ateng.job.log.clickhouse.clickhouse-key` | `""` | `CLICKHOUSE_KEY` 模式下的 `X-ClickHouse-Key` 密钥或密码 |
| `ateng.job.log.clickhouse.database` / `table` | `default` / `ateng_job_execution_log` | 目标库名与表名（强制安全标识符白名单 `^[A-Za-z_][A-Za-z0-9_]{0,63}$`，彻底防 DDL/SQL 注入） |
| `ateng.job.log.clickhouse.auto-create-table` | `true` | 是否自动幂等创建按时间与租户分区的 `MergeTree` 表（含 `bloom_filter` 与 `tokenbf_v1` 跳数索引） |
| `ateng.job.log.clickhouse.ttl-days` | `30` | 自动建表附带的表级 `TTL` 留存天数（`0..3650`，`0` 禁用自动 TTL） |
| `ateng.job.log.clickhouse.tenant-partition-buckets` | `16` | 按租户哈希分区的桶数（`1..256`，设为 `1` 时退化为纯按月分区 `toYYYYMM(logged_time)`） |
| `ateng.job.log.clickhouse.default-worker-group` | `default` | 无法解析执行元数据时兜底写入的 `worker_group` 字段 |
| `ateng.job.log.clickhouse.gzip-enabled` | `true` | `INSERT FORMAT JSONEachRow` 请求体 `Content-Encoding: gzip` 压缩开关（响应端默认自动协商并透明解压 GZIP） |
| `ateng.job.log.clickhouse.queue-capacity` / `bulk-batch-size` / `bulk-flush-interval` | `10000` / `500` / `500ms` | 异步批刷有界内存队列容量、单次 `INSERT` 最大行数与微批定时刷盘间隔 |
| `ateng.job.log.clickhouse.connect-timeout` / `request-timeout` | `5s` / `10s` | HTTP 建连超时与单次 `INSERT`/`SELECT` 请求超时 |
| `ateng.job.log.clickhouse.max-bulk-retries` / `retry-initial-backoff` | `3` / `100ms` | 批写遇网络异常、429、5xx 或缺表 404 自愈时的有限次指数退避重试参数 |
| `ateng.job.log.clickhouse.shutdown-flush-timeout` | `5s` | 停机关闭阶段优雅排空剩余缓冲日志的最长等待时长 |
| `ateng.job.log.clickhouse.max-lines-per-execution` | `50000` | 单次 `JobExecution` 业务日志软上限（超限时追加唯一一条 `SYSTEM` 截断提示） |
| `ateng.job.log.clickhouse.max-query-batch-size` / `max-search-window` | `1000` / `10000` | 单次游标查询批上限与跨执行检索允许的最大分页深度窗口 |
| `ateng.job.log.clickhouse.tail-poll-interval` / `tail-batch-size` / `terminal-drain-delay` | `300ms` / `200` / `200ms` | 实时 `tail` 短轮询周期、单批回调条数与探测终态后的尾批排空宽限时长 |
| `ateng.job.log.clickhouse.virtual-threads` | 继承全局 | 后台刷写与尾看线程是否使用 JDK 21+ 虚拟线程（全链路零 `synchronized`） |

#### 预期落盘表结构与可观测降级指标

- **自动建表与查询安全契约**：默认创建的 `MergeTree` 表以 `(toYYYYMM(logged_time), cityHash64(tenant_id) % 16)` 分区、以 `(tenant_id, execution_id, attempt, seq)` 排序，并配置 `TTL logged_time + INTERVAL <ttlDays> DAY DELETE` 与 `bloom_filter` / `tokenbf_v1` 跳数索引；关系数据库 `ateng_job_execution_log` 保持零写入。全部查询、实时 `tail` 与跨执行关键词检索均走 ClickHouse 原生 HTTP 参数化查询（`{name:Type}` + URL `param_*`），彻底免疫 SQL 注入；
- **Micrometer 降级与批刷指标**（宿主存在 `MeterRegistry` 时自动暴露）：`ateng.job.log.clickhouse.queue.size`、`ateng.job.log.clickhouse.enqueued`、`ateng.job.log.clickhouse.flushed`、`ateng.job.log.clickhouse.retried`、`ateng.job.log.clickhouse.failed`、`ateng.job.log.clickhouse.dropped`、`ateng.job.log.clickhouse.truncated` 与 `ateng.job.log.clickhouse.insert.duration`；
- **控制面能力发现与跨执行全局检索契约**：启用 `ateng-job-plugin-log-es` 或 `ateng-job-plugin-log-clickhouse` 后，`GET /ateng-job/api/v1/bootstrap` 自动下发 `capabilities.logSearch = true`，并激活 `GET /ateng-job/api/v1/logs/search`（需要 `ateng-job:log:read` 权限，支持 `keyword`/`definitionKey`/`workerGroup`/`level`/`from`/`to`/`page`/`size` 参数，强收口 `X-Tenant-Id` 与 `allowedWorkerGroups` 数据域；若未启用可检索日志插件，返回 HTTP `501` 与 `code = "LOG_SEARCH_UNAVAILABLE"`）。
