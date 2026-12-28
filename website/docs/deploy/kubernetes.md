# Kubernetes 部署（Helm Chart 与原生 YAML）

> **场景痛点**：在 Kubernetes 生产集群中部署调度中心时，安全合规团队要求非 root 容器、只读根文件系统、PodDisruptionBudget（PDB）、独立健康/就绪探针、Prometheus `ServiceMonitor` 以及零中断滚动发版排空。

仓库提供开箱即用的官方 Helm Chart（[`deploy/helm/ateng-job-server`](https://github.com/atengk/ateng-job/tree/main/deploy/helm/ateng-job-server)）与原生 Kubernetes YAML 清单（[`deploy/k8s`](https://github.com/atengk/ateng-job/tree/main/deploy/k8s)），默认遵循最小权限容器安全基线。

## 1. Helm Chart 部署（推荐）

Helm Chart 默认开启以下生产安全与高可用配置：
- `replicaCount: 2` + `PodDisruptionBudget`（`minAvailable: 1`）保障滚动发布与节点维护不中断；
- `runAsNonRoot: true`、`runAsUser: 10001`、`readOnlyRootFilesystem: true`、`allowPrivilegeEscalation: false`；
- 自动挂载 `/actuator/health/liveness` 与 `/actuator/health/readiness` 探针（就绪探针纳入 `readinessState`、`db` 与 `atengJobEngine`）；
- 可选一键开启 Prometheus Operator `ServiceMonitor`。

### 步骤 A：预先创建凭据 Secret

```bash
kubectl create namespace ateng-job

kubectl -n ateng-job create secret generic ateng-job-server-secret \
  --from-literal=datasource-password="YOUR_DB_PASSWORD" \
  --from-literal=static-token="YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS"
```

### 步骤 B：校验并安装 Helm Release

```bash
helm lint deploy/helm/ateng-job-server

helm install ateng-job-server deploy/helm/ateng-job-server \
  --namespace ateng-job \
  --set image.repository="ghcr.io/atengk/ateng-job-server" \
  --set image.tag="0.1.0-SNAPSHOT" \
  --set config.datasourceUrl="jdbc:postgresql://postgres:5432/ateng_job" \
  --set config.datasourceUsername="YOUR_DB_USER" \
  --set config.authMode="STATIC_TOKEN" \
  --set secret.existingSecret="ateng-job-server-secret" \
  --set serviceMonitor.enabled=true
```

> 若使用国内镜像源，可将 `image.repository` 切换为 `registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server`。若需配合前置网关开启 `TRUSTED_HEADER`，参见 [Fat Jar 与鉴权安全](./fat-jar-and-auth.md) 中的请求头与共享密钥配置，并在 Secret 中注入键 `trusted-secret`（Chart 模板会自动将其映射为容器环境变量 `ATENG_JOB_SERVER_TRUSTED_SECRET`）。

### 步骤 C：Ingress 代理 SSE 实时日志关键注解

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
