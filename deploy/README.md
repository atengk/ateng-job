# `ateng-job-server` 生产多形态部署手册

## 场景痛点

评估与生产运维团队希望无需自建 Spring Boot 宿主工程，即可通过一条命令（Fat Jar、`docker compose up` 或 `helm install`）拉起支持 Active-Active 多副本、无表三态轻鉴权、健康/就绪探针、Prometheus 指标与优雅停机排空的独立任务调度控制台。

## 1. 可执行 Fat Jar + SHA-256 校验

```bash
# 构建含内置控制台静态资源的 Fat Jar 并自动生成 target/checksums.txt
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests

# 校验完整性（Linux / macOS）
cd ateng-job-server/target && sha256sum -c checksums.txt

# 启用 STATIC_TOKEN 轻鉴权启动（或直接从 GitHub Releases 下载官方预编译 ateng-job-server-0.1.0.jar；默认 H2 内存库仅供体验，生产请配置 PostgreSQL/MySQL/信创库）
ATENG_JOB_SERVER_AUTH_MODE=STATIC_TOKEN \
ATENG_JOB_SERVER_STATIC_TOKEN=YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS \
java -jar ateng-job-server-0.1.0.jar
```

> 如需连接 MySQL 8 / MariaDB / 达梦 DM8 / 人大金仓 / Oracle 或外挂自定义 `SqlDialectProvider`/三方扩展插件，可将对应 JAR 分别放入 `./drivers`、 `./plugins` 目录并以相对路径 `-Dloader.path=./drivers,./plugins` 启动（默认 ZIP 布局支持 `PropertiesLauncher`，容器镜像默认 `LOADER_PATH=./drivers,./plugins` 且支持按需覆盖）。

## 2. Docker 单机体验与多副本集群（Docker Compose）

```bash
# 单机 PostgreSQL 16 + 单副本服务端
cp deploy/docker/.env.example deploy/docker/.env
# 编辑 .env 替换占位凭据后启动
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.yml up -d

# 共享库 2 副本 Active-Active 集群 + Nginx（已配置 SSE proxy_buffering off）
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.cluster.yml up -d
```

## 3. Kubernetes Helm Chart

```bash
helm lint deploy/helm/ateng-job-server
helm install ateng-job-server deploy/helm/ateng-job-server \
  --namespace ateng-job --create-namespace \
  --set config.datasourceUrl="jdbc:postgresql://postgres:5432/ateng_job" \
  --set config.authMode="STATIC_TOKEN" \
  --set secret.existingSecret="ateng-job-server-secret" \
  --set serviceMonitor.enabled=true
```

## 4. 原生 Kubernetes YAML 清单

```bash
cp deploy/k8s/secret.yaml.example deploy/k8s/secret.yaml
# 替换 YOUR_* 占位凭据后按序部署
kubectl apply -f deploy/k8s/namespace.yaml
kubectl apply -f deploy/k8s/configmap.yaml
kubectl apply -f deploy/k8s/secret.yaml
kubectl apply -f deploy/k8s/deployment.yaml
kubectl apply -f deploy/k8s/service.yaml
```

## 预期探针与鉴权响应

- `GET /actuator/health/liveness` → `200 {"status":"UP"}`
- `GET /actuator/health/readiness` → `200 {"status":"UP"}`（已纳入 `readinessState`、`db` 与 `atengJobEngine` 指示器；默认不向公网泄露组件明细，如需排查细节可临时开启 `management.endpoint.health.show-details=always`）
- `GET /actuator/prometheus` → `200` 且暴露 `ateng_job_*` 指标
- `GET /` → `302 Location: /ateng-job/`
- `STATIC_TOKEN` 模式下未带/错带 Bearer 访问 `/ateng-job/api/v1/bootstrap` 返回 `401 UNAUTHORIZED`，携带正确令牌返回 `200`（`authMode: "server-static-token"`）
- `NONE` 模式下启动日志输出醒目 `[SECURITY WARNING]` 横幅，严禁用于生产环境
