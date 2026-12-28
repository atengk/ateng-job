# `ateng-job-server` 生产多形态部署手册

> **场景痛点**：运维与评估团队希望无需自建 Spring Boot 宿主工程，即可通过一条命令（Fat Jar、`docker compose up` 或 `helm install`）拉起支持 Active-Active 多副本、无表三态轻鉴权、健康/就绪探针、Prometheus 指标与优雅停机排空的独立任务调度中心。

## 双部署拓扑对比

<DocDiagram
  src="/images/diagrams/deployment-topologies.svg"
  alt="嵌入式 P2P 多副本集群与独立 ateng-job-server 多副本集群拓扑对比"
  caption="图 1：基于三正交角色开关的两大 M1 生产部署拓扑（零 Redis / ZooKeeper 强制依赖）"
/>

## 1. 可执行 Fat Jar + SHA-256 校验与外置驱动

```bash
# 打包内置控制台静态资源的 Fat Jar 并自动生成 checksums.txt（ZIP 布局支持 PropertiesLauncher）
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests

# 校验完整性
(cd ateng-job-server/target && sha256sum -c checksums.txt)

# 启用 STATIC_TOKEN 无表轻鉴权启动（默认 H2 仅限评估；生产请配置 PG / MySQL / 信创库）
ATENG_JOB_SERVER_AUTH_MODE=STATIC_TOKEN \
ATENG_JOB_SERVER_STATIC_TOKEN=YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS \
java -Dloader.path=./drivers -jar ateng-job-server/target/ateng-job-server-0.1.0-SNAPSHOT.jar
```

> 如需连接 MySQL 8 / MariaDB / 达梦 DM8 / 人大金仓 / Oracle，只需将对应 JDBC 驱动 JAR 放入 `./drivers`（容器内挂载至 `/app/drivers`）。

### 无表三态轻鉴权模式

| 模式（`ATENG_JOB_SERVER_AUTH_MODE`） | 行为与适用场景 |
| :--- | :--- |
| `NONE` | 仅限本地评估（启动输出醒目 `[SECURITY WARNING]` 横幅，严禁用于生产） |
| `STATIC_TOKEN` | 恒定时间比对 `Authorization: Bearer` 令牌；缺失配置时启动快速失败 |
| `TRUSTED_HEADER` | 适配前置认证网关（Nginx / OAuth2 Proxy / Envoy），支持共享密钥校验、`X-Forwarded-Permissions`（显式空/非法值不回退默认权限） |

## 2. 官方多架构镜像（GHCR + 国内阿里云 ACR）

每次发版自动构建并推送 `linux/amd64` + `linux/arm64` 双架构镜像（正式版额外推送 `:latest`）：

```bash
# GitHub Container Registry（海外/CI 推荐）
docker pull ghcr.io/atengk/ateng-job-server:0.1.0-SNAPSHOT

# 阿里云容器镜像服务 ACR（国内加速推荐）
docker pull registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:0.1.0-SNAPSHOT
```

## 3. Docker Compose 单机与双副本 Nginx SSE 集群

```bash
cp deploy/docker/.env.example deploy/docker/.env
# 编辑 .env 替换 POSTGRES_PASSWORD 与高熵 ATENG_JOB_SERVER_STATIC_TOKEN（严禁提交至 Git）

# 单机 PostgreSQL 16 + 单副本服务端
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.yml up -d

# 共享库 2 副本 Active-Active 集群 + Nginx（已配置 proxy_buffering off 保障 SSE 不断链）
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.cluster.yml up -d
```

> 国内环境可在 `.env` 中将 `ATENG_JOB_IMAGE` 切换为 `registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:<tag>`。

### 实测探针与鉴权响应（PostgreSQL 16 实跑结果）

- `GET /actuator/health/liveness` → `200 {"status":"UP"}`
- `GET /actuator/health/readiness` → `200 {"status":"UP"}`（纳入 `readinessState`、`db` 与 `atengJobEngine`）
- `GET /actuator/prometheus` → `200`（实测包含 `ateng_job_*` 指标）
- `GET /ateng-job/` → `200`（内置 React 19 控制台静态 SPA）
- 未携带令牌访问 `GET /ateng-job/api/v1/bootstrap` → `401`
- 携带正确 Bearer 访问 `GET /ateng-job/api/v1/bootstrap` → `200`（`authMode: "server-static-token"`）
- 双副本集群 `GET /ateng-job/api/v1/nodes` → 返回 2 个 `ONLINE` 节点（`server-node-1`、`server-node-2`，角色 `["SCHEDULER","CONSOLE"]`）

## 4. 3 副本嵌入式集群与强杀 Failover 实战

仓库提供 [samples/sample-embedded-cluster](https://github.com/atengk/ateng-job/tree/main/samples/sample-embedded-cluster) 演示 3 个直连同一 PostgreSQL 的业务副本并发抢占与 `SIGKILL` 宕机自愈：

```bash
./mvnw -B -pl samples/sample-embedded-cluster -am package -DskipTests
docker compose -f samples/sample-embedded-cluster/docker-compose.yml up -d

# 核验 3 个 ONLINE 节点并派发 18 条均衡短任务
curl http://127.0.0.1:18101/cluster/nodes
curl -X POST "http://127.0.0.1:18101/cluster/dispatch-batch?count=18&sleepMs=120"
```

<DocShot
  src="/images/screenshots/nodes-cluster.png"
  alt="Docker Compose 实跑 3 副本嵌入式集群节点监控视图"
  caption="图 2：集群节点页——3 个直连 PostgreSQL 16 的嵌入式副本实时展示 ONLINE 心跳、角色掩码与并发槽位"
/>

## 5. Kubernetes Helm Chart 与原生 YAML

### Helm Chart 安装（默认 2 副本 + 非 root 10001 + 只读根文件系统 + PDB）

```bash
helm lint deploy/helm/ateng-job-server
helm install ateng-job-server deploy/helm/ateng-job-server \
  --namespace ateng-job --create-namespace \
  --set config.datasourceUrl="jdbc:postgresql://postgres:5432/ateng_job" \
  --set config.authMode="STATIC_TOKEN" \
  --set secret.existingSecret="ateng-job-server-secret" \
  --set serviceMonitor.enabled=true
```

### `k3d-dev` 真机实测输出（脱敏）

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

通过 `kubectl port-forward svc/ateng-job-server 18090:8080` 实测：`readiness` 返回 `{"status":"UP"}`、`/actuator/prometheus` 含 `ateng_job_` 指标、未认证请求返回 `401`、携带 `STATIC_TOKEN` 返回 `200` 且 `/nodes` 返回 2 个 `ONLINE` Pod。

### 原生 Kubernetes YAML 清单

```bash
cp deploy/k8s/secret.yaml.example deploy/k8s/secret.yaml
# 替换 YOUR_* 占位凭据后按序应用
kubectl apply -f deploy/k8s/namespace.yaml
kubectl apply -f deploy/k8s/configmap.yaml
kubectl apply -f deploy/k8s/secret.yaml
kubectl apply -f deploy/k8s/deployment.yaml
kubectl apply -f deploy/k8s/service.yaml
```

已在 `k3d-dev` 集群通过 `kubectl apply --dry-run=server` 校验（临时命名空间校验输出）：

```text
configmap/ateng-job-server-config created (server dry run)
deployment.apps/ateng-job-server created (server dry run)
service/ateng-job-server created (server dry run)
```
