# `ateng-job-server` 生产多形态部署手册

## 场景痛点

评估与生产运维团队希望无需自建 Spring Boot 宿主工程，也不必手工拼装 Redis、Loki、S3/MinIO、Elasticsearch/OpenSearch、ClickHouse、`cel-java` 或消息队列客户端依赖 JAR，即可通过一条命令（Fat Jar、`docker compose up` 或 `helm install`）拉起支持 Active-Active 多副本、跨库 `/internal/worker/*` 长轮询、全量 M2/M3 内置插件按需激活、`DynamicSharding` 动态切片、`WorkflowDag` 工作流编排、跨执行全文日志检索、四态轻鉴权（默认 `ACCESS_TOKEN` 无用户托管令牌）、健康/就绪探针、Prometheus 指标与优雅停机排空的独立云原生分布式任务调度中心。

> **全量官方插件内置且默认关闭**：`ateng-job-server` 已原位内置全部 M2/M3 官方插件（Redis 无状态 Pub/Sub 唤醒、Grafana Loki 3.0+ 日志、S3/MinIO 热缓冷归日志、Elasticsearch/OpenSearch 全文检索日志、ClickHouse 列存全文检索日志、`cel-java` 沙箱表达式、Webhook / Kafka / RabbitMQ / RocketMQ 5.x 旁路事件以及内置 `HttpJob`），**默认全部处于关闭态**（零外部中间件依赖即可独立启动），仅通过标准 `ATENG_JOB_*` 环境变量即可一键激活任意组合（四款外置日志插件 Loki / S3 / ES / ClickHouse 严格互斥，同时启用两款及以上会在启动期快速失败）。

## 1. 可执行 Fat Jar + SHA-256 校验与外置 `loader.path`

```bash
# 构建含内置控制台静态资源的 Fat Jar 并自动生成 target/checksums.txt
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests

# 校验完整性（Linux / macOS）
cd ateng-job-server/target && sha256sum -c checksums.txt

# 启用人机控制台 ACCESS_TOKEN（支持控制台动态签发与吊销分级凭据，纯无表场景可设 STATIC_TOKEN） + 跨库机器 HMAC_SHA256 鉴权 + Redis 唤醒 + ClickHouse 全文日志检索 + CEL 表达式沙箱启动
ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN \
ATENG_JOB_SERVER_STATIC_TOKEN=YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS \
ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED=true \
ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256 \
ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GLOBAL_SECRET=YOUR_WORKER_HMAC_SECRET_MIN_32_CHARS \
ATENG_JOB_WAKEUP_REDIS_ENABLED=true \
ATENG_JOB_WAKEUP_REDIS_URI=redis://127.0.0.1:6379/0 \
ATENG_JOB_LOG_CLICKHOUSE_ENABLED=true \
ATENG_JOB_LOG_CLICKHOUSE_ENDPOINT=http://127.0.0.1:8123 \
ATENG_JOB_EXPR_CEL_ENABLED=true \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-1.0.0.jar
```

> 如需连接 MySQL 8 / MariaDB / 达梦 DM8 / 人大金仓 / Oracle 或外挂自定义 `SqlDialectProvider` / 三方扩展插件，可将对应 JAR 分别放入当前工作目录的 `./drivers`、`./plugins` 目录并以相对路径 `-Dloader.path=./drivers,./plugins` 启动（默认 ZIP 布局支持 `PropertiesLauncher`，容器镜像默认 `WORKDIR /app` 与 `LOADER_PATH=./drivers,./plugins` 保持完全一致）。

## 2. Docker 单机体验与多副本集群（Docker Compose）

```bash
# 单机 PostgreSQL 16 + 单副本服务端（100% 兼容 M1 既有 .env，M2 插件按需开启）
cp deploy/docker/.env.example deploy/docker/.env
# 编辑 .env 替换占位凭据后启动
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.yml up -d

# 2 副本 Active-Active 分布式中心 + Nginx（同时护航 SSE 不断链与 /internal/worker/* 长轮询）
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.cluster.yml up -d
```

> 若想一条命令体验完整跨库云原生集群，请参阅 [samples/sample-distributed-cluster/README.md](../samples/sample-distributed-cluster/README.md)；若想体验 M3 动态切片、跨微服务菱形条件工作流（`RULE_TREE` + `CEL`）、断点续跑与 ClickHouse/ES 全局日志检索，请参阅 [samples/sample-m3-orchestration/README.md](../samples/sample-m3-orchestration/README.md)。

## 3. Kubernetes Helm Chart

```bash
helm lint deploy/helm/ateng-job-server

# 最小化安装（零外部中间件，默认启用 ACCESS_TOKEN 托管令牌模式，纯无表可改为 STATIC_TOKEN）
helm install ateng-job-server deploy/helm/ateng-job-server \
  --namespace ateng-job --create-namespace \
  --set config.datasourceUrl="jdbc:postgresql://postgres:5432/ateng_job" \
  --set config.authMode="ACCESS_TOKEN" \
  --set secret.existingSecret="ateng-job-server-secret" \
  --set serviceMonitor.enabled=true

# M3 企业级高阶编排中心：一键开启 ACCESS_TOKEN 托管令牌 + HMAC 机器鉴权 + Redis 唤醒 + ClickHouse（或 ES）全文日志检索 + cel-java 沙箱表达式
helm upgrade --install ateng-job-server deploy/helm/ateng-job-server \
  --namespace ateng-job --create-namespace \
  --set config.datasourceUrl="jdbc:postgresql://postgres:5432/ateng_job" \
  --set config.authMode="ACCESS_TOKEN" \
  --set config.workerTransportEnabled="true" \
  --set config.workerAuthMode="HMAC_SHA256" \
  --set config.plugins.redisWakeup.enabled="true" \
  --set config.plugins.redisWakeup.uri="redis://redis:6379/0" \
  --set config.plugins.clickHouseLog.enabled="true" \
  --set config.plugins.clickHouseLog.endpoint="http://clickhouse:8123" \
  --set config.plugins.celExpr.enabled="true" \
  --set secret.existingSecret="ateng-job-server-secret"
```

## 4. 原生 Kubernetes YAML 清单

```bash
cp deploy/k8s/secret.yaml.example deploy/k8s/secret.yaml
# 替换 YOUR_* 占位凭据后按序部署（未启用的插件密钥留空即可，Deployment 全部使用 optional: true 挂载）
kubectl apply -f deploy/k8s/namespace.yaml
kubectl apply -f deploy/k8s/configmap.yaml
kubectl apply -f deploy/k8s/secret.yaml
kubectl apply -f deploy/k8s/deployment.yaml
kubectl apply -f deploy/k8s/service.yaml
```

## 预期探针与鉴权响应

- `GET /actuator/health/liveness` → `200 {"status":"UP"}`
- `GET /actuator/health/readiness` → `200 {"status":"UP"}`（已纳入 `readinessState`、`db` 与 `atengJobEngine` 指示器；开启 `management.endpoint.health.show-details=always` 时可查看 `plugins` 激活插件明细：`wakeup`、`logStore`、`logSearch`、`celExpression`、`eventSinks`、`workerTransport`、`httpJob`）
- `GET /actuator/prometheus` → `200` 且暴露 `ateng_job_*` 指标
- `GET /` → `302 Location: /ateng-job/`
- `STATIC_TOKEN` / `ACCESS_TOKEN` 模式下未带/错带 Bearer 访问 `/ateng-job/api/v1/bootstrap` 返回 `401 UNAUTHORIZED`，携带正确令牌返回 `200`（`authMode` 分别为 `"server-static-token"` / `"server-access-token"`；`ACCESS_TOKEN` 模式下非嵌入态的引导根令牌与全局令牌管理员同步获得 `capabilities.accessTokens: true` 并解锁控制台「访问令牌」管理菜单；`capabilities.logSearch` 与 `capabilities.celExpression` 实时反映 ES/ClickHouse 日志检索与 CEL 表达式插件激活状态）
- `/internal/worker/*` 与人机控制台令牌彻底隔离，生产建议配置 `ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256`
- `NONE` 模式下启动日志输出醒目 `[SECURITY WARNING]` 横幅，严禁用于生产环境
