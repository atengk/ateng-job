# 核心 SPI 扩展与工程工具箱

> **场景痛点**：企业落地基础设施组件时，常需要替换 JSON 序列化实现、定制参数表单 Schema 生成器、接入私有监控/追踪体系、扩展专有数据库方言或条件表达式引擎，或在日常开发、压测与上线前快速运行官方示例与自动化脚本。本页汇总 AtengJob 全部开放 SPI、5 个官方示例工程与 `scripts/`、`benchmarks/` 工具箱。

## 1. 后端核心 SPI 扩展全景

在 Spring Boot 宿主中，以下核心接口全部采用 `@ConditionalOnMissingBean`（单实例覆盖）或 `ObjectProvider` 多 Bean 聚合装配，均支持零侵入定制：

### 1.1 四大一等插件接缝（M1 → M2/M3 零重构演进契约）

| 插件接缝接口 | 包路径 | 默认实现 | 已交付插件与扩展方向 |
| :--- | :--- | :--- | :--- |
| **`ExecutionTransport`** | `io.github.atengk.job.core.spi` | `DirectJdbcTransport` | 已交付零 DB 纯 JDK 17 长轮询实现 `ateng-job-transport-http`（`HttpPullTransport`）与 `ateng-job-worker-spring-boot-starter`（详见 [零 DB 跨库执行器](./remote-worker.md)）；引擎源码物理隔离禁止绕过此接口直连 DB |
| **`ScheduleWakeupNotifier`** | `io.github.atengk.job.core.spi` | `InMemoryScheduleWakeupNotifier` / `PostgresListenWakeupNotifier` | 已交付独立插件 `ateng-job-plugin-wakeup-redis`（MIT 协议 `Lettuce` 无状态 Pub/Sub + Redis 7 分片广播，宕机零丢任务退回 DB 轮询，详见 [配置参考](../reference/configuration.md#_10-redis-无状态-pub-sub-唤醒插件-ateng-job-plugin-wakeup-redis)） |
| **`JobLogStore` / `SearchableJobLogStore`** | `io.github.atengk.job.core.spi` | `JdbcJobLogStore` | 已交付四款纯 JDK 零 SDK 插件（启动期单选互斥）：`ateng-job-plugin-log-loki`（Loki 3.0+，见 [第 11 节](../reference/configuration.md#_11-grafana-loki-3-0-纯-jdk-零-sdk-日志存储插件-ateng-job-plugin-log-loki)）、`ateng-job-plugin-log-s3`（S3/MinIO 热缓冷归，见 [第 12 节](../reference/configuration.md#_12-s3-minio-纯-jdk-sigv4-热缓冷归日志存储插件-ateng-job-plugin-log-s3)）、`ateng-job-plugin-log-es`（ES 8/9 与 OpenSearch 2/3 全文检索，见 [第 19 节](../reference/configuration.md#_19-elasticsearch-opensearch-纯-jdk-日志与全文检索插件-ateng-job-plugin-log-es)）与 `ateng-job-plugin-log-clickhouse`（ClickHouse `MergeTree` 高压缩检索，见 [第 20 节](../reference/configuration.md#_20-clickhouse-纯-jdk-列存日志与全文检索插件-ateng-job-plugin-log-clickhouse)）；后两者同时实现 `SearchableJobLogStore` 激活跨执行全局检索 |
| **`ExecutionEventSink`** | `io.github.atengk.job.core.spi` | `LoggingAlertExecutionEventSink`（多 Bean 自动经 `CompositeExecutionEventSink` 聚合） | 内核沉淀共享异步背压基座（`AsyncExecutionEventSink`），已完整交付 4 类官方独立插件：`ateng-job-plugin-event-webhook`（纯 JDK 防 SSRF + HMAC-SHA256 验签，见 [第 13 节](../reference/configuration.md#_13-webhook-纯-jdk-零-sdk-旁路事件插件-ateng-job-plugin-event-webhook)）、`ateng-job-plugin-event-kafka`（Apache-2.0 `kafka-clients` 分区广播与宿主配置复用，见 [第 14 节](../reference/configuration.md#_14-apache-kafka-旁路事件插件-ateng-job-plugin-event-kafka)）、`ateng-job-plugin-event-rabbitmq`（`amqp-client` Exchange/Routing Key 模板路由与持久化，见 [第 16 节](../reference/configuration.md#_16-rabbitmq-旁路事件插件-ateng-job-plugin-event-rabbitmq)）与 `ateng-job-plugin-event-rocketmq`（RocketMQ 5.x 官方 Shaded `rocketmq-client-java` 面向 5.x Proxy，见 [第 17 节](../reference/configuration.md#_17-apache-rocketmq-5-x-旁路事件插件-ateng-job-plugin-event-rocketmq)），下游抖动与队列满均非阻塞安全降级不阻断主状态机 |

### 1.2 宿主桥接与内核扩展 SPI

| SPI 接口 | 默认实现（Spring Boot / 纯 Java） | 装配策略 | 典型自定义场景 |
| :--- | :--- | :--- | :--- |
| **`ConnectionProvider` + `TransactionHookRegistry`** | `SpringDataSourceConnectionProvider` / `DataSourceConnectionProvider` / `ThreadBoundConnectionProvider` | 单 Bean 覆盖 | 接入非 Spring 事务框架（如 JTA、Guice、自定义连接路由） |
| **`SqlDialect` / `SqlDialectProvider`** | `DialectDetector`（8 套内置 + `ansi`） | `@Bean SqlDialect` 最高优先 / `ServiceLoader` SPI | 扩展 SQL Server、DB2 或私有国产库（详见 [多库方言与扩展](./databases-and-dba.md)） |
| **`JobJsonCodec`** | `JacksonJobJsonCodec` / `DefaultJobJsonCodec` | 单 Bean 覆盖 | 定制日期/枚举序列化规则，或平滑适配 Jackson 3 / Spring Boot 4 |
| **`JobSchemaGenerator`** | `VictoolsJobSchemaGenerator` / `ReflectionJobSchemaGenerator` | 单 Bean 覆盖 | 追加自定义注解（如 Swagger `@Schema`）映射至控制台 JSON Schema 动态表单 |
| **`JobObservationListener`** | `MicrometerJobObservationListener` + `atengJobTraceMdcObservationListener` | **多 Bean 自动经 `CompositeJobObservationListener` 聚合** | 接入内部 APM、自研指标上报或审计埋点（含 `beforeExecute` / `onEnqueue` / `onClaimed` / `onCompleted` / `onRetried` / `onScheduleScan` / `onLeaseSweep` 钩子） |
| **`TraceContextProvider`** | `MicrometerTraceContextProvider`（存在 `Tracer` 时）/ `W3cTraceContextSupport::extractFromMdc` | 单 Bean 覆盖 | 接入 SkyWalking / OpenTelemetry / 内部自研 Trace 上下文 |
| **`AtengJobAuthProvider`** | `SpringSecurityAtengJobAuthProvider` / `ServerAuthProvider` / `AllowAllAtengJobAuthProvider` | 单 Bean 覆盖 | 对接 Sa-Token、Apache Shiro、自研 JWT 或公司统一认证体系 |
| **`TenantScopeResolver`** | 未注册（默认单租户 `default`） | 单 Bean 激活 | 开启 SaaS 多租户行隔离与 `global` 平台域管理 |
| **`WorkflowConditionEvaluator`** | `RuleTreeConditionEvaluator`（内核内置） | 多 Bean 按 `ExpressionType` 聚合 | 扩展工作流 `CONDITION` 节点表达式引擎（官方提供沙箱插件 `ateng-job-plugin-expr-cel`） |

### 自定义 `JobObservationListener` 多 Bean 叠加示例

```java
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.spi.JobObservationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CustomJobTelemetryConfig {

    @Bean
    JobObservationListener customAuditListener(AuditMetricClient auditClient) {
        return new JobObservationListener() {
            @Override
            public void onCompleted(String tenantId,
                                    String definitionKey,
                                    String workerGroup,
                                    JobExecutionStatus status,
                                    long durationMs) {
                auditClient.record(tenantId, definitionKey, status.name(), durationMs);
            }
        };
    }
}
```

## 2. 官方分级示例工程导航（`samples/`）

仓库内置 5 个开箱可运行的官方示例工程，分别对应单机尝鲜、同库多副本高可用、企业门户免登嵌入、跨库云原生分布式集群与 M3 动态切片/工作流/全局检索编排集群：

| 示例工程 | 默认端口与库 | 演示亮点 | 启动方式 |
| :--- | :--- | :--- | :--- |
| [`sample-embedded-quickstart`](https://github.com/atengk/ateng-job/tree/main/samples/sample-embedded-quickstart) | `:8080` + H2 内存库 | `@AtengJob`、同事务订单延迟关单（`/demo/orders/{id}`）、DTO Schema 查看（`/demo/orders/job-schema`）、控制台全视图 | `spring-boot:run` 直启 |
| [`sample-embedded-cluster`](https://github.com/atengk/ateng-job/tree/main/samples/sample-embedded-cluster) | `:18101~18103` + PG 16 / 任意外置库 | 3 副本同库嵌入式 Active-Active 集群、均衡并发消费（`/cluster/dispatch-batch`）、`SIGKILL` 强杀宕机 Failover、`run-cluster.sh` 直连剧本 | Docker Compose / `run-cluster.sh` |
| [`sample-host-integration`](https://github.com/atengk/ateng-job/tree/main/samples/sample-host-integration) | `:8081` + H2 内存库 | Spring Security / Sa-Token 双模式权限映射、多租户隔离、完整企业模拟门户（`/host/index.html`）、`sidebar: 'hidden'` 导航接管、Token 吊销与 401 静默续期 | 联编 UI 后 `java -jar` 启动 |
| [`sample-distributed-cluster`](https://github.com/atengk/ateng-job/tree/main/samples/sample-distributed-cluster) | `:18080` + PG 16 / Redis 7 / Loki 3.7 / MinIO | 9 容器完整跨库分布式集群：双副本 `ateng-job-server` + 2 个零 DB 微服务 + Redis 唤醒 + 一变量切换 Loki/MinIO + 广播/`HttpJob` + 单中心宕机切流与一键冒烟脚本 | Docker Compose / `smoke-cluster.sh` |
| [`sample-m3-orchestration`](https://github.com/atengk/ateng-job/tree/main/samples/sample-m3-orchestration) | `:18180` + PG 16 / Redis 7 / ClickHouse（或 ES 8） | M3 完整编排集群：4 个零 DB 微服务、`DynamicSharding` 并发分片与失败续跑、跨 3 组菱形 `WorkflowDag`（`RULE_TREE` + `CEL` + `ALL_ACTIVE_SUCCESS` + 断点续跑）与全局日志检索 | Docker Compose / `smoke-orchestration.sh` |

复制即用的示例启动命令：

```bash
# 1. 单机尝鲜示例（:8080 + H2）
./mvnw -pl samples/sample-embedded-quickstart -am spring-boot:run

# 2. 3 副本嵌入式集群与 Failover 示例（:18101~18103 + PG 16）
docker compose -f samples/sample-embedded-cluster/docker-compose.yml up -d

# 3. 企业门户免登嵌入与双模式权限映射示例（:8081，含前端控制台联编）
./mvnw -B -Pbuild-ui -pl ateng-job-ui,samples/sample-host-integration -am package -DskipTests \
  && java -jar samples/sample-host-integration/target/sample-host-integration-1.1.0-SNAPSHOT.jar

# 4. 9 容器跨库云原生分布式集群与全链路冒烟（:18080）
docker compose -f samples/sample-distributed-cluster/docker-compose.yml up -d --build
bash samples/sample-distributed-cluster/smoke-cluster.sh

# 5. M3 动态切片、跨 3 组工作流与 ClickHouse/ES 全局日志检索集群（:18180）
docker compose -f samples/sample-m3-orchestration/docker-compose.yml up -d --build
bash samples/sample-m3-orchestration/smoke-orchestration.sh
```

## 3. 工程提效与压测脚本工具箱（`scripts/` & `benchmarks/`）

| 脚本 | 核心用途 | 常用参数 / 演练入口 |
| :--- | :--- | :--- |
| **`scripts/dev-stack.sh`** | 并行拉起示例后端与 Vite React 19 控制台热更新，支持自定义端口与非根 `context-path` | `--backend-port` / `--frontend-port` / `--context-path` / `--dry-run` |
| **`scripts/export-ddl.sh`** | 导出全部或指定方言的幂等全量（`V001..V004` 共 12 表）或增量（`--version V002\|V003\|V004`）建表 SQL 与校验和账本供 DBA 审批 | `--list` / `--dialect <name>` / `--version all\|V001\|V002\|V003\|V004` / `--stdout` / `--out ./ddl --rebuild` |
| **`scripts/verify-xinchuang.sh`** | 达梦 DM8 / 人大金仓 / Oracle 六阶段兼容性验证剧本（`V001 → V002 → V003 → V004` 平滑升级与热表回填、双空 `bizKey`、并发 CAS、`SAVEPOINT`、V002/V003/V004 约束与全量直建 12 表一致性） | `--target all\|dm8\|kingbase\|oracle` / `--dry-run` / `--driver-jar` |
| **`benchmarks/run-benchmarks.sh`** | 一键拉起 5 容器基础设施运行 4 组公开性能基准（纯 RDBMS、Redis 唤醒、跨库长轮询、JDBC/Loki/S3 日志） | `--suite all` / `--quick` / `--virtual-threads` / `--dry-run` |
| **`samples/sample-embedded-cluster/run-cluster.sh`** | 免 Docker Compose，直连任意外部 PG/MySQL/达梦实例拉起 3 个嵌入式 JVM 副本演练集群抢占 | `--dry-run` |
| **`scripts/verify-release-manifest.sh`** | 校验 21 个 Maven Central 发布制品（18 业务 JAR + 3 POM）、BOM 1:1 对齐与分级 Enforcer 白名单一致性 | 无需参数，直接执行校验 |
| **`scripts/commit.sh`** | Conventional Commits 规范化提交门面（支持 `-n` 演练、`-l` 条目、`-c`/`-i` 关单） | `-t feat -s core -m "说明" -n` |
| **`scripts/release.sh`** | 语义化版本发版防呆脚本（主干检查、工作区洁净检查、Tag 唯一性检查、`-n` 演练） | `v1.0.0 --dry-run` |

高频脚本命令速查（支持复制即用）：

```bash
# 前后端联调热更新（支持非根 context-path 与干跑预览）
bash scripts/dev-stack.sh --backend-port 8080 --frontend-port 5173 --context-path /biz-app --base-path /ops-job
bash scripts/dev-stack.sh --dry-run

# 导出 DBA 审批 DDL（列表 / 单库输出 / 存量 V004 增量 / 全库重建）
bash scripts/export-ddl.sh --list
bash scripts/export-ddl.sh --dialect postgresql --stdout
bash scripts/export-ddl.sh --dialect all --version V004 --out ./ddl
bash scripts/export-ddl.sh --dialect all --out ./ddl --rebuild

# 信创 / Oracle 六阶段兼容性剧本（干跑与直连达梦实测）
bash scripts/verify-xinchuang.sh --target all --dry-run
ATENG_JOB_DB_PASS=YOUR_DB_PASSWORD bash scripts/verify-xinchuang.sh \
  --target dm8 \
  --driver-jar ./drivers/DmJdbcDriver18.jar \
  --jdbc-url jdbc:dm://127.0.0.1:5236 \
  --username SYSDBA

# 公开基准压测 / 发布清单校验 / 3 副本直连演练 / 规范提交 / 发版防呆演练
bash benchmarks/run-benchmarks.sh --dry-run
bash scripts/verify-release-manifest.sh
bash samples/sample-embedded-cluster/run-cluster.sh --dry-run
bash scripts/commit.sh -t feat -s core -m "说明" -n
bash scripts/release.sh v1.0.0 --dry-run
```

### 预期脚本演练输出示例

执行 `bash scripts/verify-xinchuang.sh --target dm8 --dry-run` 时，无需先拉取达梦镜像即可验证 `V001..V004` DDL 导出、校验和一致性与六阶段剧本：

```text
[INFO] 导出 dm8 V001 基线、V002/V003/V004 增量与全量 V004 幂等 DDL -> /tmp/ateng-job-xinchuang.XXXXXX
==================================================================
[DRY-RUN] 目标方言: dm8（镜像占位: dm8:latest）
  V001 基线 DDL: /tmp/ateng-job-xinchuang.XXXXXX/ateng-job-dm8-V001.sql
  V002 增量 DDL: /tmp/ateng-job-xinchuang.XXXXXX/ateng-job-dm8-V002-incremental.sql
  V003 增量 DDL: /tmp/ateng-job-xinchuang.XXXXXX/ateng-job-dm8-V003-incremental.sql
  V004 增量 DDL: /tmp/ateng-job-xinchuang.XXXXXX/ateng-job-dm8-V004-incremental.sql
  V004 全量 DDL: /tmp/ateng-job-xinchuang.XXXXXX/ateng-job-dm8-V004.sql（12 表与四版本 SHA-256 一致）
  验证步骤 1: 执行 V001 -> V002 -> V003 -> V004 幂等增量升级，校验默认列、热表回填与版本账本(V001..V004, success=1)
  验证步骤 2: 插入两行 active_biz_key_hash=NULL 共存 + 重复非空 hash 拦截
  验证步骤 3: 执行标准 ANSI version=0 乐观锁 CAS 抢占（1 -> 0）
  验证步骤 4: 外层业务事务内 SAVEPOINT 局部回滚冲突并完整提交宿主业务行
  验证步骤 5: 验证 V002 两表、V003 四表与 V004 节点观测列/lease_owner 索引约束
  验证步骤 6: 验证全量 V004 直建 DDL 幂等重放与增量升级 12 表/关键列/版本账本校验和一致性
[SUCCESS] 信创/Oracle 验证剧本执行完成（target=dm8, dryRun=true）。
```
