# 官方云原生中间件插件指南

> **场景痛点**：纯关系数据库嵌入式架构足以覆盖大多数中小规模调度场景；当业务迈向数十个微服务节点、高频毫秒级延迟触发、单日千万行结构化日志、需要接入企业级监控/事件总线或复杂工作流条件表达式时，如何不重写业务任务代码、不污染核心引擎依赖树，像拼装乐高一样按需叠加 Redis、Grafana Loki、S3/MinIO、MQ 与 CEL 沙箱能力？本页给出全部官方独立插件的定位、依赖红线、适用边界与一键组合模板。

---

## 1. 四大接缝与工作流扩展官方插件全景

AtengJob 内核层（`core` / `storage-jdbc` / `engine`）永远只依赖 **JDK 17 + `slf4j-api`**。以下全部独立插件均物理隔离在 `ateng-job-plugins/` 独立模块中（绝不经默认嵌入式 Starter 或 Worker Starter 隐式传递）；全部 **10 个** M2/M3 官方中间件与表达式插件均已预置内置于 `ateng-job-server`（默认全关，凭标准 `ATENG_JOB_*` 环境变量零重打包按需激活），嵌入式 Spring Boot 工程按需单独声明对应依赖并开启开关即可：

| 插件接缝 | Maven 坐标 (`io.github.atengk:*`) | 底层依赖与协议 | 故障降级 / 架构边界 | `ateng-job-server` 内置开关 |
| :--- | :--- | :--- | :--- | :--- |
| **接缝二：无状态唤醒** | `ateng-job-plugin-wakeup-redis` | `Lettuce` (MIT) | 仅做无状态 Pub/Sub 唤醒；Redis 宕机自动退回 DB 轮询，**零丢任务** | `ATENG_JOB_WAKEUP_REDIS_ENABLED` |
| **接缝三：云原生日志** | `ateng-job-plugin-log-loki` | **纯 JDK 17**（零 SDK） | 适配 Loki 3.0+ Structured Metadata；WS 尾看受阻自动降级短轮询 | `ATENG_JOB_LOG_LOKI_ENABLED` |
| **接缝三：冷归档日志** | `ateng-job-plugin-log-s3` | **纯 JDK 17**（零 SDK，自研 SigV4） | 运行期短命热缓 + 终态 `.jsonl.gz` 归档 + Retention 兜底补归（与其余外置日志后端互斥） | `ATENG_JOB_LOG_S3_ENABLED` |
| **接缝三：全文检索日志** | `ateng-job-plugin-log-es` | **纯 JDK 17**（零 SDK） | 双兼容 Elasticsearch 8/9 与 OpenSearch 2/3；有界异步 `_bulk` + `search_after` + 跨执行全文检索（零 JDBC 热表双写） | `ATENG_JOB_LOG_ES_ENABLED` |
| **接缝三：列存检索日志** | `ateng-job-plugin-log-clickhouse` | **纯 JDK 17**（零 SDK） | 自动幂等建 `MergeTree` 表（租户/时间分区 + 表级 `TTL`）；GZIP `JSONEachRow` 异步批刷 + `param_*` 防注入查询与跨执行检索（零 JDBC 热表双写） | `ATENG_JOB_LOG_CLICKHOUSE_ENABLED` |
| **接缝四：Webhook 事件** | `ateng-job-plugin-event-webhook` | **纯 JDK 17**（零 SDK） | 有界异步背压队列 + 防 SSRF 护栏 + HMAC 签名，绝不阻塞主调度 | `ATENG_JOB_EVENT_WEBHOOK_ENABLED` |
| **接缝四：Kafka 事件** | `ateng-job-plugin-event-kafka` | `kafka-clients` (Apache-2.0) | 只读单向终态/告警广播，支持 `DEFINITION_KEY`/`EXECUTION_ID`/`TENANT_ID` 分区键 | `ATENG_JOB_EVENT_KAFKA_ENABLED` |
| **接缝四：RabbitMQ 事件** | `ateng-job-plugin-event-rabbitmq` | `amqp-client` (Apache-2.0) | 模板化 Routing Key 与 Publisher Confirms，仅单向广播不介入派发 | `ATENG_JOB_EVENT_RABBITMQ_ENABLED` |
| **接缝四：RocketMQ 事件** | `ateng-job-plugin-event-rocketmq` | `rocketmq-client-java` 5.x Shaded (Apache-2.0) | **仅适用 Apache RocketMQ 5.x Proxy（gRPC）**，不兼容 4.x NameServer；零黑名单泄漏 | `ATENG_JOB_EVENT_ROCKETMQ_ENABLED` |
| **工作流条件扩展：CEL 沙箱** | `ateng-job-plugin-expr-cel` | `dev.cel:cel` (Apache-2.0，Enforcer 定点隔离) | `WorkflowConditionEvaluator` SPI 的 `CEL` 表达式模式；强制 AST 深度/推导迭代/步数上限，零反射 RCE | `ATENG_JOB_EXPR_CEL_ENABLED` |

> **核心不变量红线**：Redis 与全部 MQ 插件均**严格不介入任务持久化与派发主链路**。RDBMS 永远是任务定义、状态机与活跃租约的唯一事实源；即使 Redis 或 MQ 集群完全不可用，任务也不会丢失或重复执行。

<DocDiagram
  src="/images/diagrams/distributed-pull-and-plugins.svg"
  alt="AtengJob 四大插件接缝与 10 个官方云原生中间件及表达式插件协作架构图"
  caption="图 1：四大插件接缝与 10 大官方插件（传输 / Redis 唤醒 / 四选一云原生日志 / 4 类旁路事件 / CEL 沙箱）在 ateng-job-server 调度中心的装配边界与降级路径"
/>

---

## 2. 按场景选型与适用边界

### 2.1 触发唤醒：何时开启 `ateng-job-plugin-wakeup-redis`？

- **纯 DB 自适应轮询**：单库 1~3 节点、接受百毫秒~秒级触发延迟时，无需引入 Redis；PostgreSQL 专有部署可优先尝试零外部依赖的 `ATENG_JOB_WAKEUP_POSTGRES_LISTEN_ENABLED=true`。
- **开启 Redis 无状态唤醒**：当存在 **跨库多中心 `ateng-job-server` 副本**、**4+ 个高频工作节点** 或期望 **亚 20ms 跨节点延迟并削减 85%+ 数据库空轮询 QPS** 时启用（实测数据见 [公开性能基准报告](../reference/benchmarks.md)）。支持单机/主从（`STANDALONE`）、哨兵（`SENTINEL`）、集群（`CLUSTER`）与 Redis 7+ 分片广播（`sharded-pub-sub: true`）。

<DocShot
  src="/images/charts/bench-redis-wakeup.png"
  alt="Redis 无状态唤醒对比纯 DB 轮询实测收益图"
  caption="图：开启 Redis 无状态 Pub/Sub 唤醒后，空闲期数据库空轮询 QPS 最高削减 98.2%，跨节点触发 P99 延迟从 376.8ms 降至 45.8ms"
/>

### 2.2 云原生日志：`JDBC` vs `Grafana Loki 3.0+` vs `S3 / MinIO` vs `Elasticsearch / OpenSearch` vs `ClickHouse` 选型

| 对比维度 | JDBC 裁剪日志表（默认） | Grafana Loki 3.0+ (`log-loki`) | S3 / MinIO 热缓冷归 (`log-s3`) | Elasticsearch / OpenSearch (`log-es`) | ClickHouse (`log-clickhouse`) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **主库压力** | 全量写主库（受 Retention 周期清理） | **零主库写入**（全部外置至 Loki） | 运行期短命热缓，**终态归档即清空热行** | **零主库写入**（有界异步 `_bulk` 批刷，不双写 JDBC 热表） | **零主库写入**（GZIP `JSONEachRow` 异步批刷 `MergeTree`，不双写 JDBC 热表） |
| **实时尾看能力** | 原生 SSE 毫秒级轮询 | 纯 JDK WebSocket `/loki/api/v1/tail`（反代受阻自动降级短轮询） | 运行期直读 JDBC 热表实时 SSE，终态透明流式解压 `.jsonl.gz` | 原生 `search_after` 短轮询 + 终态排空防丢尾行 | 原生 `param_*` 参数化游标短轮询 + 终态排空防丢尾行 |
| **跨执行全文检索** | 不支持 | 不支持 | 不支持 | **原生支持 `SearchableJobLogStore`**（倒排全文分词检索） | **原生支持 `SearchableJobLogStore`**（列存高压缩 + `tokenbf_v1` 跳数索引检索） |
| **适用生态** | 零额外中间件极简起步 | 已有 Grafana/Loki 3.0+ 可观测体系（要求开启 `allow_structured_metadata: true`） | 已有 AWS S3 / 阿里云 OSS / 腾讯云 COS / 华为云 OBS / MinIO，追求极低长期归档存储成本 | 已有 Elasticsearch 8.x/9.x 或 OpenSearch 2.x/3.x，需要跨执行全文关键词检索与高频日志外置 | 已有 ClickHouse，追求海量日志高压缩低成本列存长期留存（表级 `TTL`）与跨执行检索 |
| **互斥约束** | 默认兜底 | 接缝三外置日志后端仅允许单选（与其余外置日志插件启动期互斥拦截） | 接缝三外置日志后端仅允许单选（与其余外置日志插件启动期互斥拦截） | 接缝三外置日志后端仅允许单选（与 Loki/S3/ClickHouse 启动期互斥拦截） | 接缝三外置日志后端仅允许单选（与 Loki/S3/ES 启动期互斥拦截） |

<DocShot
  src="/images/charts/bench-log-backends.png"
  alt="JDBC、Grafana Loki 3.7 与 MinIO S3 高频日志存储实测对比图"
  caption="图 3：40,000 行结构化日志压测对比——Loki 实现主库零写入，MinIO S3 归档后较主库压缩 24.8 倍（15,208 KB → 613.8 KB）"
/>

启用 `ateng-job-plugin-log-es` 或 `ateng-job-plugin-log-clickhouse` 后，控制台左侧自动挂载「日志检索」入口，支持跨 `WorkerGroup` 全文关键词高亮与一键回溯单执行 SSE 上下文：

<DocShot
  src="/images/screenshots/log-search-light.png"
  dark-src="/images/screenshots/log-search-dark.png"
  alt="ES 与 ClickHouse 插件驱动的跨工作组全局日志检索控制台画面"
  caption="图 4：启用 ES / OpenSearch 或 ClickHouse 插件后自动解锁的「日志检索」视图——支持多工作组全文检索、<mark> 高亮、默认自动换行与直达 SSE 日志行（亮/暗双主题）"
/>

### 2.3 旁路事件总线：4 类插件可任意多路叠加

不同于接缝三外置日志后端必须单选互斥，4 个接缝四事件插件通过 `CompositeExecutionEventSink` **原生支持任意多路同时开启**（例如同时推送飞书/钉钉 Webhook 告警 + 向 Kafka 广播全量终态事件流供数仓 SLA 统计），且共享统一 `AsyncExecutionEventSink` 有界队列、背压丢弃保护与 6 项 `ateng.job.event.*` Micrometer 指标。

::: tip Apache RocketMQ 5.x 适用范围边界
`ateng-job-plugin-event-rocketmq` 采用 Apache 官方 5.x Shaded 客户端 `org.apache.rocketmq:rocketmq-client-java`（Apache-2.0，不暴露 Guava/Netty/gRPC 冲突类）。它**仅对接 Apache RocketMQ 5.x Proxy 节点（默认端口 `8081`）**，不支持传统 RocketMQ 4.x NameServer（`9876`）Remoting 协议。如存量环境仍为 RocketMQ 4.x，可通过自定义 `ExecutionEventSink` Bean 桥接或改用 Webhook / Kafka 旁路通道。
:::

### 2.4 工作流条件表达式双引擎：何时启用 `ateng-job-plugin-expr-cel`？

- **内置零反射 `RULE_TREE`（默认，零额外依赖）**：内核原生支持结构化布尔树（`all`/`any`/`not` 与常见比较、集合算子），可直接覆盖绝大多数条件分支路由场景，且保持核心层与默认 Starter 100% 零 Guava/Protobuf/ANTLR4 污染。
- **按需叠加 `ateng-job-plugin-expr-cel`（`CEL` 沙箱模式）**：当工作流 `CONDITION` 节点需要跨字段算术、集合推导（`all`/`exists`/`filter`/`map`）、字符串/RE2 线性正则组合判断时，引入 `ateng-job-plugin-expr-cel` 并开启 `ateng.job.expr.cel.enabled=true` 即可启用 `CEL` 引擎（同一条件节点内可与 `RULE_TREE` 分支混排协作）。
- **纵深沙箱护栏与快速失败契约**：插件仅向表达式暴露只读 `workflow` 与 `nodes` 数据上下文，不注册任何文件/网络/系统环境/反射扩展函数，并在保存期与运行期强制拦截非法语法、非布尔返回、超深嵌套与超成本预算表达式；未装配或关闭插件时，`/bootstrap` 下发 `capabilities.celExpression = false`，保存或调度含 `CEL` 分支的工作流均立即返回 `EXPRESSION_ENGINE_UNAVAILABLE`。

---

## 3. 复制即用组合配置模板

### 独立 `ateng-job-server` 环境变量一键组合（零代码、零重打包）

```bash
ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED=true \
ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256 \
ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_ORDERS="YOUR_ORDERS_SECRET_32" \
ATENG_JOB_WAKEUP_REDIS_ENABLED=true \
ATENG_JOB_WAKEUP_REDIS_URI="redis://127.0.0.1:6379/0" \
ATENG_JOB_LOG_LOKI_ENABLED=true \
ATENG_JOB_LOG_LOKI_ENDPOINT="http://127.0.0.1:3100" \
ATENG_JOB_EVENT_WEBHOOK_ENABLED=true \
ATENG_JOB_EVENT_WEBHOOK_URL="https://hooks.example.com/ateng-job" \
ATENG_JOB_EVENT_WEBHOOK_SIGNING_SECRET="YOUR_WEBHOOK_HMAC_SECRET_32" \
ATENG_JOB_EVENT_KAFKA_ENABLED=true \
ATENG_JOB_EVENT_KAFKA_BOOTSTRAP_SERVERS="127.0.0.1:9092" \
ATENG_JOB_EVENT_ROCKETMQ_ENABLED=true \
ATENG_JOB_EVENT_ROCKETMQ_ENDPOINTS="127.0.0.1:8081" \
ATENG_JOB_EXPR_CEL_ENABLED=true \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-0.3.0.jar
```

> 如需启用跨执行全文日志检索（四日志后端仅可单选其一），关闭 `ATENG_JOB_LOG_LOKI_ENABLED=false` 后任选其一即可：
> - **ClickHouse 列存检索**：`ATENG_JOB_LOG_CLICKHOUSE_ENABLED=true`、`ATENG_JOB_LOG_CLICKHOUSE_ENDPOINT="http://127.0.0.1:8123"`
> - **Elasticsearch / OpenSearch 全文检索**：`ATENG_JOB_LOG_ES_ENABLED=true`、`ATENG_JOB_LOG_ES_ENDPOINT="http://127.0.0.1:9200"`

### 嵌入式 Spring Boot 按需引入单个或多个插件

```xml
<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-spring-boot-starter</artifactId>
  </dependency>
  <!-- 按需叠加 Redis 无状态唤醒与 MinIO/S3 热缓冷归日志 -->
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-plugin-wakeup-redis</artifactId>
  </dependency>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-plugin-log-s3</artifactId>
  </dependency>
</dependencies>
```

```yaml
ateng:
  job:
    wakeup:
      redis:
        enabled: true
        uri: ${REDIS_URI:redis://127.0.0.1:6379/0}
    log:
      s3:
        enabled: true
        endpoint: ${S3_ENDPOINT:http://127.0.0.1:9000}
        region: us-east-1
        bucket: ateng-job-logs
        access-key: ${S3_ACCESS_KEY:YOUR_S3_ACCESS_KEY}
        secret-key: ${S3_SECRET_KEY:YOUR_S3_SECRET_KEY}
        addressing-style: PATH_STYLE
        auto-create-bucket: true
```

---

## 4. 预期就绪探针插件装配回执

启动后访问 `/actuator/health/readiness`（开启 `MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS=always`），即可在 `components.atengJobEngine.details.plugins` 中核验当前真实生效的插件组合：

```json
{
  "status": "UP",
  "components": {
    "atengJobEngine": {
      "status": "UP",
      "details": {
        "plugins": {
          "wakeup": "redis",
          "logStore": "clickhouse",
          "logSearch": true,
          "celExpression": true,
          "eventSinks": ["logging-alert", "webhook", "kafka", "rocketmq"],
          "workerTransport": true,
          "httpJob": false
        }
      }
    }
  }
}
```

- 切换为 S3/MinIO 热缓冷归模式后，`logStore` 变为 `"s3"`，`eventSinks` 自动追加 `"s3-archive"` 终态归档监听器；
- 启用 `ateng-job-plugin-log-es` 或 `ateng-job-plugin-log-clickhouse` 后，访问 `GET /ateng-job/api/v1/bootstrap` 可在 `capabilities.logSearch` 中看到 `true`（默认 JDBC / Loki / S3 模式下为 `false`），此时具备 `ateng-job:log:read` 权限的操作主体可通过 `GET /ateng-job/api/v1/logs/search?keyword=timeout&level=ERROR&page=1&size=20` 执行跨 `JobExecution` 全文检索（自动强收口租户与 `allowedWorkerGroups`，显式传入未授权 `workerGroup` 返回 `403 WORKER_GROUP_FORBIDDEN`；未启用可检索插件时优雅返回 `501 LOG_SEARCH_UNAVAILABLE`）；
- 无论运行在嵌入式 Spring Boot 宿主还是独立 `ateng-job-server` 中，全部四款接缝三外置日志插件（Loki、S3/MinIO、Elasticsearch/OpenSearch、ClickHouse）均内置启动期单选互斥守卫——若误将任意两个及以上外置日志后端开关同时置为 `true`（如 `ateng.job.log.loki.enabled=true` 与 `ateng.job.log.es.enabled=true`，或对应 `ATENG_JOB_LOG_*_ENABLED=true` 环境变量），容器刷新阶段会直接抛出清晰的中文 `IllegalStateException` 快速失败，绝不产生依赖类路径加载顺序的隐式覆盖。

---

## 下一步

- 查阅全部 10 个官方插件的逐字段属性表与默认值 → [全量配置参考](../reference/configuration.md)
- 查看 Redis 唤醒降载、Loki 与 S3 实测吞吐与体积对比 → [公开性能基准报告](../reference/benchmarks.md)
- 体验一键切换 Loki / MinIO S3 的 9 容器完整集群 → [跨库云原生分布式集群实战](../deploy/distributed-cluster.md)
- 体验一键切换 ClickHouse / Elasticsearch + CEL 沙箱与跨微服务工作流 → [M3 编排与全局检索集群实战](../deploy/m3-orchestration.md)
