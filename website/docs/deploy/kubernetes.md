# Kubernetes 部署（Helm Chart 与原生 YAML）

> **场景痛点**：在 Kubernetes 生产集群中部署调度中心时，安全合规团队要求非 root 容器、只读根文件系统、PodDisruptionBudget（PDB）、独立健康/就绪探针、Prometheus `ServiceMonitor` 以及零中断滚动发版排空。

仓库提供开箱即用的官方 Helm Chart（[`deploy/helm/ateng-job-server`](https://github.com/atengk/ateng-job/tree/main/deploy/helm/ateng-job-server)）与原生 Kubernetes YAML 清单（[`deploy/k8s`](https://github.com/atengk/ateng-job/tree/main/deploy/k8s)），默认遵循最小权限容器安全基线。

## 1. Helm Chart 部署（推荐）

Helm Chart 默认开启以下生产安全与高可用配置：
- `replicaCount: 2` + `PodDisruptionBudget`（`minAvailable: 1`）保障滚动发布与节点维护不中断；
- `runAsNonRoot: true`、`runAsUser: 10001`、`readOnlyRootFilesystem: true`、`allowPrivilegeEscalation: false`；
- 自动挂载 `/actuator/health/liveness` 与 `/actuator/health/readiness` 探针（就绪探针纳入 `readinessState`、`db` 与 `atengJobEngine`）；
- 可选一键开启 Prometheus Operator `ServiceMonitor`。

### 第一步：预先创建凭据 Secret

```bash
kubectl create namespace ateng-job

kubectl -n ateng-job create secret generic ateng-job-server-secret \
  --from-literal=datasource-password="YOUR_DB_PASSWORD" \
  --from-literal=static-token="YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS"
```

### 第二步：预览、安装、升级或离线导入 Helm Chart

官方 Chart 发布于 GHCR OCI 仓库（`oci://ghcr.io/atengk/charts/ateng-job-server`），无需 `helm repo add`（如需体验预发版可将版本号替换为对应 `-rc.x`；全量制品总览见 [下载、安装与官方制品仓库](../reference/packages-and-releases.md)）：

```bash
# 1. 导出并查看完整默认 values.yaml
helm show values oci://ghcr.io/atengk/charts/ateng-job-server --version 1.1.0 > values.yaml

# 2. 直接从 GHCR OCI 仓库幂等安装或滚动升级（推荐；默认启用 ACCESS_TOKEN，纯无表可改为 STATIC_TOKEN）
helm upgrade --install ateng-job-server oci://ghcr.io/atengk/charts/ateng-job-server \
  --version 1.1.0 \
  --namespace ateng-job --create-namespace \
  --set image.repository="ghcr.io/atengk/ateng-job-server" \
  --set image.tag="1.1.0" \
  --set config.datasourceUrl="jdbc:postgresql://postgres:5432/ateng_job" \
  --set config.datasourceUsername="YOUR_DB_USER" \
  --set config.authMode="ACCESS_TOKEN" \
  --set secret.existingSecret="ateng-job-server-secret" \
  --set serviceMonitor.enabled=true

# 3. 内网 / 政企离线环境：先在外网拉取离线 .tgz 包，再拷贝至内网集群安装
helm pull oci://ghcr.io/atengk/charts/ateng-job-server --version 1.1.0
helm upgrade --install ateng-job-server ./ateng-job-server-1.1.0.tgz \
  --namespace ateng-job --create-namespace \
  -f values-offline.yaml

# 4. 从仓库源码本地校验并安装
helm lint deploy/helm/ateng-job-server
helm upgrade --install ateng-job-server deploy/helm/ateng-job-server \
  --namespace ateng-job --create-namespace \
  --set image.tag="1.1.0" \
  --set config.datasourceUrl="jdbc:postgresql://postgres:5432/ateng_job" \
  --set config.datasourceUsername="YOUR_DB_USER" \
  --set config.authMode="ACCESS_TOKEN" \
  --set secret.existingSecret="ateng-job-server-secret"
```

### Helm `values.yaml` 核心可配置项速查

| 参数路径 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `replicaCount` | `2` | Active-Active 副本数 |
| `image.repository` / `image.tag` | `ghcr.io/atengk/ateng-job-server` / Chart `appVersion` | 容器镜像仓库与标签（国内可切阿里云 ACR） |
| `config.datasourceUrl` / `datasourceUsername` | `jdbc:postgresql://postgres:5432/ateng_job` / `ateng_job` | 数据库连接串与用户名 |
| `config.workerGroup` / `virtualThreads` / `schemaAutoMigrate` | `default` / `"false"` / `"true"` | 工作组、虚拟线程与建表开关（生产建议 `schemaAutoMigrate: "false"`；使用 `ACCESS_TOKEN` 时同步由 DBA 预导 `SERVER_AUTH_V001` 单表 DDL） |
| `config.schedulerEnabled` / `workerEnabled` / `consoleEnabled` | `"true"` / `"false"` / `"true"` | 三正交角色开关 |
| `config.consoleBasePath` / `consoleFrameAncestors` | `"/ateng-job"` / `"'self'"` | 控制台挂载路径与 `CSP frame-ancestors` 白名单 |
| `config.authMode` / `multiTenantEnabled` | `"ACCESS_TOKEN"` / `"false"` | 五态轻鉴权（`ACCESS_TOKEN`/`TRUSTED_HEADER_OR_ACCESS_TOKEN`/`STATIC_TOKEN`/`TRUSTED_HEADER`/`NONE`）与多租户开关 |
| `config.workerAuthMode` / `workerTransport*` | `"NONE"` / `20s..30s` | M2 跨库 `/internal/worker/*` 独立机器鉴权（生产建议 `HMAC_SHA256`）与长轮询参数 |
| `config.httpJob.*` / `config.plugins.*` | 全部默认 `"false"` | 一键按需启用内置 `HttpJob`、Redis 唤醒、Loki/S3/ES/ClickHouse 四日志（模板内置任意两两冲突互斥拦截）、`celExpr` 沙箱与 Webhook/Kafka/RabbitMQ/RocketMQ 5.x 旁路事件 |
| `config.javaOpts` | `-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError` | JVM 内存与 OOM 退出参数 |
| `config.extraEnv` | `[]` | 透传任意附加环境变量（如 `ATENG_JOB_STORAGE_DIALECT`、按 `WorkerGroup` 隔离的 `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_*` 等） |
| `secret.existingSecret` | `""` | 引用外部 Secret（均按 `optional: true` 挂载，100% 兼容既有 M1 三键 `datasource-password`/`static-token`/`trusted-secret`，并支持增量扩展 `worker-hmac-global-secret` 及各插件凭据键） |
| `podDisruptionBudget.enabled` / `minAvailable` | `true` / `1` | 滚动发版与节点维护可用性保护 |
| `startupProbe` / `livenessProbe` / `readinessProbe` | `/actuator/health/liveness` & `readiness` | 启动、存活与就绪探针（含 `db` + `atengJobEngine`） |
| `resources.requests` / `limits` | `250m/512Mi` → `1/1Gi` | 容器 CPU 与内存配额 |
| `ingress.enabled` / `annotations` | `false` / 已预置 `proxy-buffering: "off"` & `proxy-read-timeout: "3600"` | Ingress 暴露与 SSE 防缓冲注解 |
| `serviceMonitor.enabled` / `path` | `false` / `/actuator/prometheus` | Prometheus Operator 指标抓取配置 |
| `terminationGracePeriodSeconds` | `45` | Pod 终止宽限期（须大于 Spring 与 Worker 停机超时） |

> 若使用国内镜像源，可将 `image.repository` 切换为 `registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server`。若需配合前置网关开启 `TRUSTED_HEADER`，参见 [Fat Jar 与鉴权安全](./fat-jar-and-auth.md) 中的请求头与共享密钥配置，并在 Secret 中注入键 `trusted-secret`（Chart 模板会自动将其映射为容器环境变量 `ATENG_JOB_SERVER_TRUSTED_SECRET`）。

### 在 Kubernetes 中注入外置 JDBC 驱动与自定义方言 JAR

官方镜像已内置 H2 与 PostgreSQL JDBC 驱动，并在工作目录 `/app` 下默认启用相对路径 `-Dloader.path=./drivers,./plugins`（对应容器内 `/app/drivers` 与 `/app/plugins`，可通过 Helm `config.loaderPath` 或 `LOADER_PATH` 环境变量覆盖）。如需连接 MySQL 8 / MariaDB / 达梦 DM8 / 人大金仓 / Oracle、加载自定义 `SqlDialectProvider` SPI 或三方扩展插件，按部署方式任选其一：

- **搭配官方 Helm Chart（推荐不可变衍生镜像）**：通过 3 行 `Dockerfile` 将审批通过的 JDBC 驱动与方言插件打入企业私有镜像，再通过 `--set image.repository=<私仓镜像>` 安装，兼顾只读根文件系统与零模板侵入：

```dockerfile
FROM ghcr.io/atengk/ateng-job-server:1.1.0
COPY --chown=10001:10001 drivers/*.jar /app/drivers/
```

- **搭配原生 K8s YAML（`deploy/k8s/deployment.yaml`）**：直接为容器追加 `volumeMounts`（`mountPath: /app/drivers`，`readOnly: true`），配合只读 PVC 或通过 `initContainers` 从内部制品库拉取驱动 JAR 到共享 `emptyDir` 卷。

### 第三步：Ingress 代理 SSE 实时日志关键注解

使用 NGINX Ingress Controller 暴露 `/ateng-job/` 时，务必关闭代理缓冲并延长读超时，避免 SSE 实时日志流被缓冲或 60 秒自动断开：

```yaml
metadata:
  annotations:
    nginx.ingress.kubernetes.io/proxy-buffering: "off"
    nginx.ingress.kubernetes.io/proxy-read-timeout: "3600"
    nginx.ingress.kubernetes.io/proxy-send-timeout: "3600"
```

### `k3d-dev` 真机集群实测输出（脱敏）

```text
NAME                                    READY   STATUS    RESTARTS   AGE
pod/ateng-job-server-5c5f7f4dbb-29tsw   1/1     Running   0          17s
pod/ateng-job-server-5c5f7f4dbb-mrhv5   1/1     Running   0          17s
pod/postgres                            1/1     Running   0          89s

NAME                       TYPE        CLUSTER-IP      EXTERNAL-IP   PORT(S)    AGE
service/ateng-job-server   ClusterIP   10.43.115.113   <none>        8080/TCP   17s
service/postgres           ClusterIP   10.43.62.178    <none>        5432/TCP   89s

NAME                                          MIN AVAILABLE   MAX UNAVAILABLE   ALLOWED DISRUPTIONS   AGE
poddisruptionbudget.policy/ateng-job-server   1               N/A               1                     17s
```

通过 `kubectl -n ateng-job port-forward svc/ateng-job-server 18090:8080` 实测结果：
- `GET /actuator/health/readiness` 返回 `200 {"status":"UP"}`；
- `GET /actuator/prometheus` 返回 `200` 且包含 `ateng_job_*` 指标；
- 未认证访问 `/ateng-job/api/v1/bootstrap` 返回 `401`，携带正确 `Authorization: Bearer` 返回 `200`；
- `GET /ateng-job/api/v1/nodes` 返回 2 个 `ONLINE` Pod（节点 ID 与 Pod 名一一对应）。

## 2. 原生 Kubernetes YAML 清单部署

对于使用 Kustomize、Argo CD 或纯原生 `kubectl` 的团队，可直接复用 `deploy/k8s/` 清单：

```bash
cp deploy/k8s/secret.yaml.example deploy/k8s/secret.yaml
# 编辑 secret.yaml，替换 YOUR_* 占位凭据（严禁将真实 secret.yaml 提交至 Git）

kubectl apply -f deploy/k8s/namespace.yaml
kubectl apply -f deploy/k8s/configmap.yaml
kubectl apply -f deploy/k8s/secret.yaml
kubectl apply -f deploy/k8s/deployment.yaml
kubectl apply -f deploy/k8s/service.yaml
```

已在 `k3d-dev` 集群通过 `kubectl apply --dry-run=server` 服务端预检：

```text
configmap/ateng-job-server-config created (server dry run)
deployment.apps/ateng-job-server created (server dry run)
service/ateng-job-server created (server dry run)
```

## 3. 滚动发版与优雅排空对齐建议

为确保 Pod 收到 `SIGTERM` 时既不再承接新请求、又能把在途任务干净执行完并主动注销 `WorkerNode` 心跳，建议保持以下超时梯度关系：

```text
ateng.job.worker.shutdown-timeout (如 20s)
  < spring.lifecycle.timeout-per-shutdown-phase (如 30s)
    < Kubernetes terminationGracePeriodSeconds (如 45s)
```

## 下一步：接入业务执行端（Worker-Only）

集群中独立部署 `ateng-job-server` 后，业务 Pod 无需填写服务端 URL，只需引入 Starter、共享同一数据库并启用纯 Worker 角色（`scheduler=false, worker=true, console=false`）即可自动注册 `@AtengJob` 并认领任务，完整配置见 [独立 `ateng-job-server` 如何接入业务执行端](./index.md#独立-ateng-job-server-如何接入业务执行端-worker-only)。
