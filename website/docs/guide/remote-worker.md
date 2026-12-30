# 零 DB 跨库执行器与远程 `HttpJobClient` 接入指南

> **场景痛点**：在微服务拆分架构中，订单、账务、物流等业务服务各管各的数据库，安全合规明确禁止业务服务直连调度中心数据库，同时内网防火墙也不允许调度中心主动反向连接业务 Pod 端口。引入物理隔离的接缝一 Starter **`ateng-job-worker-spring-boot-starter`** 后，业务微服务无需任何 `DataSource`、无需 `spring-jdbc`、无需暴露任何入站监听端口，仅凭单向出站 HTTP 非阻塞长轮询即可接入 `ateng-job-server` 集群，且原有 `@AtengJob` 业务代码一行不改。

---

## 1. 架构原理与依赖洁癖红线

<DocDiagram
  src="/images/diagrams/distributed-pull-and-plugins.svg"
  alt="AtengJob M2 跨库 HTTP 长轮询与云原生插件全链路拓扑图"
  caption="图：零 DB 业务微服务通过单向出站 HTTP/1.1 长轮询 + HMAC_SHA256 接入双副本 ateng-job-server 调度中心，中心按需装配 Redis 唤醒、Loki/S3 日志与旁路事件插件"
/>

- **零数据库与零 Netty 依赖**：`ateng-job-worker-spring-boot-starter` 基于纯 JDK 17 `java.net.http.HttpClient` 实现 `HttpPullTransport` 与 `HttpJobClient`，通过 Maven Enforcer 硬拦截 `io.netty:*`、`ateng-job-storage-jdbc` 与全部中间件插件，绝不污染业务微服务的依赖树；
- **零入站端口穿透防火墙**：所有协议交互（处理器元数据上报、非阻塞长轮询认领、批量心跳续期与协作取消感知、gzip 日志归口、幂等终态结算与 `HttpJobClient` 控制调用）均由 Worker 单向出站发起；
- **按 `WorkerGroup` 强绑定鉴权防越权**：生产开启 `HMAC_SHA256` 后，每个业务微服务的 `WorkerGroup` 持有独立签名密钥，服务端在路由与存储前双层校验请求头签名与载荷归属，跨组访问或伪造 `executionId` 一律返回 `403 WORKER_GROUP_FORBIDDEN`；
- **多中心自动轮询与故障短熔断**：支持配置 L7 网关地址或逗号分隔的多台 `ateng-job-server` 地址列表，主中心宕机后自动短熔断并在秒级无缝切流至健康中心节点。

---

## 2. 复制即用的最小引入与配置

### 第一步：引入依赖（零 `spring-boot-starter-jdbc` / 零 `DataSource`）

::: code-group

```xml [Maven (pom.xml)]
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.atengk</groupId>
      <artifactId>ateng-job-bom</artifactId>
      <version>0.2.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-worker-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    implementation(platform("io.github.atengk:ateng-job-bom:0.2.0"))
    implementation("io.github.atengk:ateng-job-worker-spring-boot-starter")
}
```

:::

### 第二步：配置中心地址与 `HMAC_SHA256` 分组密钥（`application.yml`）

```yaml
ateng:
  job:
    node-id: ${HOSTNAME:worker-orders-1}
    worker-group: orders
    virtual-threads: true
    remote:
      # 支持单个 Nginx/Ingress 入口，或逗号分隔的多台 ateng-job-server 地址列表
      server-urls: ${ATENG_JOB_REMOTE_SERVER_URLS:https://jobs.internal:8080}
      long-poll-wait: 20s
      connect-timeout: 3s
      request-timeout: 8s
      circuit-breaker-failure-threshold: 2
      circuit-breaker-open-duration: 5s
      auth:
        mode: HMAC_SHA256
        hmac:
          secret: ${ATENG_JOB_WORKER_HMAC_ORDERS:YOUR_ORDERS_HMAC_SECRET_MIN_32_CHARS}
          fixed-worker-group: orders
    worker:
      enabled: true
      max-concurrency: 8
      lease-duration: 30s
      heartbeat-interval: 5s
      shutdown-timeout: 20s
    log:
      batch-size: 50
      flush-interval: 250ms
      mirror-to-slf4j: true
      mdc-bridge-enabled: true
```

> 对应的 `ateng-job-server` 中心端需开启 `ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED=true`、`ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256` 并配置同组密钥 `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_ORDERS=YOUR_ORDERS_HMAC_SECRET_MIN_32_CHARS`（详见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)）。

---

## 3. 编写 `@AtengJob` 处理器与远程 `HttpJobClient` 调用

### 业务任务定义（与嵌入式同库模式 100% 一致）

```java
import io.github.atengk.job.spring.annotation.AtengJob;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.model.JobResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class OrderFulfillmentJobs {

    private static final Logger log = LoggerFactory.getLogger(OrderFulfillmentJobs.class);

    public record OrderFulfillmentParams(String orderNo, int batchSize, String channel) {}

    @AtengJob(
        name = "order-fulfillment",
        displayName = "跨库订单履约批处理",
        workerGroup = "orders",
        cron = "0 */15 * * * *",
        zoneId = "Asia/Shanghai"
    )
    public JobResult fulfill(JobContext ctx, OrderFulfillmentParams params) {
        ctx.logInfo("开始执行跨库履约: orderNo=" + params.orderNo() + ", batchSize=" + params.batchSize());
        // 开启 mdc-bridge-enabled=true 时，普通 SLF4J 日志亦自动经 gzip 归口上报至中心日志后端
        log.info("履约明细校验通过: orderNo={}", params.orderNo());
        return JobResult.ok("fulfilled:" + params.orderNo());
    }
}
```

### 通过远程 `HttpJobClient` 动态入队与取消

`ateng-job-worker-spring-boot-starter` 自动将 `HttpJobClient` 注册为 Spring `JobClient` Bean，业务代码可按完全一致的 `JobClient` 接口执行动态定义管理、延迟入队、按 `bizKey` 取消、触发与查询：

```java
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.EnqueueRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;

@Service
public class OrderTimeoutService {

    private final JobClient jobClient;

    public OrderTimeoutService(JobClient jobClient) {
        this.jobClient = jobClient;
    }

    /**
     * 跨库远程入队属于显式非同事务 HTTP 调用：建议在本地事务提交后（afterCommit）触发，
     * 并传入稳定的业务幂等键 bizKey + IGNORE_EXISTING，避免网络超时重试造成重复入队。
     */
    public void scheduleOrderCloseAfterCommit(String orderNo) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                jobClient.enqueue(EnqueueRequest.builder("order-fulfillment")
                        .params(new OrderFulfillmentJobs.OrderFulfillmentParams(orderNo, 1, "timeout-close"))
                        .delay(Duration.ofMinutes(15))
                        .bizKey("order-close:" + orderNo)
                        .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                        .build());
            }
        });
    }
}
```

::: warning 事务边界声明（重要）
与同库嵌入式 Starter 支持本地 ACID `TransactionalEnqueue` 不同，跨库 `HttpJobClient` 经由 HTTP 请求向独立调度中心写库，**本质属于显式非同事务远程调用**。如遇网络超时或抖动，调度中心可能已落盘；务必为关键业务入队设置稳定 `bizKey`（配合 `IGNORE_EXISTING` 或 `RESCHEDULE_IF_PENDING`）并在本地事务提交后补偿重试，或对强同事务延迟场景切换嵌入式 Starter。
:::

---

## 4. 预期启动输出、节点落库形态与错误码

### 预期启动诊断日志

```text
INFO  AtengJobWorkerStartupDiagnosticReporter : [AtengJob][Worker] 零 DB 跨库执行端启动完成诊断摘要:
  mode=REMOTE_HTTP_PULL, nodeId=worker-orders-1, workerGroup=orders,
  serverUrls=[https://jobs.internal:8080], authMode=HMAC_SHA256,
  registeredHandlers=1, maxConcurrency=8, longPollWait=PT20S,
  virtualThreads=true, gzipLogs=true,
  note=跨库 HttpJobClient 为显式非同事务调用（如需本地同事务入队请配合 bizKey 事务提交后补偿或切换同库嵌入式 Starter）
```

### 预期节点查询响应（`GET /ateng-job/api/v1/nodes`）

```json
{
  "items": [
    {
      "nodeId": "worker-orders-1",
      "workerGroup": "orders",
      "status": "ONLINE",
      "transportMode": "HTTP_PULL",
      "registeredHandlers": ["order-fulfillment"],
      "maxConcurrency": 8,
      "activeCount": 0
    }
  ]
}
```

### 预期节点观测实景与横向扩展表现

<DocShot
  src="/images/screenshots/nodes-cluster.png"
  alt="集群节点页展示 DIRECT_JDBC 与 HTTP_PULL 混合拓扑"
  caption="图：控制台「集群节点」视图直观区分 DIRECT_JDBC（嵌入式直连）与 HTTP_PULL（跨库长轮询）接入模式、并发槽位负载与已注册处理器"
/>

<DocShot
  src="/images/charts/bench-http-pull-scaling.png"
  alt="跨库 HttpPullTransport 长轮询横向扩展实测曲线"
  caption="图：1 → 2 → 4 台零 DB 远程节点横向扩展实测：集群吞吐平滑放量至 2.72x，单台中心 JVM 堆占用与 CPU 维持克制（详测见公开性能基准报告）"
/>

### 常见跨库安全拦截响应

| HTTP 状态码 | 错误码 | 触发原因与排查方式 |
| :---: | :--- | :--- |
| `401` | `AUTH_INVALID_SIGNATURE` | 服务端与 Worker 对应 `WorkerGroup` 的 HMAC 密钥不一致或经反向代理改写了原始路径 |
| `401` | `AUTH_TIMESTAMP_EXPIRED` | 客户端与服务端时钟偏移超出 `max-clock-skew`（默认 `5m`），请校对 NTP |
| `401` | `AUTH_NONCE_REPLAYED` | 重复提交相同 `X-Ateng-Worker-Nonce` 防重放头 |
| `403` | `WORKER_GROUP_FORBIDDEN` | 试图以 `orders` 组密钥认领、查询、写入或入队归属 `billing` 组的定义/执行/节点 |

---

## 下一步

- 一键运行包含双中心 + 双零 DB 业务微服务的完整 9 容器集群 → [跨库云原生分布式集群实战](../deploy/distributed-cluster.md)
- 按需叠加 Redis 无状态唤醒、Loki/S3 日志与旁路事件插件 → [官方云原生中间件插件指南](./cloud-native-plugins.md)
- 查阅 `ateng.job.remote.*` 全部配置项 → [全量配置参考](../reference/configuration.md)
