# Docker 与 Compose 集群部署

> **场景痛点**：团队需要在开发、测试或中小规模生产服务器上用一条命令拉起连接真实 PostgreSQL / MySQL 的单机或双活多副本调度服务，同时避免手写 Nginx SSE 防缓冲配置和跨架构（x86/ARM）镜像构建烦恼。

## 1. 官方多架构镜像（GHCR + 国内阿里云 ACR）

每次版本发布流水线均自动构建并推送 `linux/amd64` 与 `linux/arm64` 双架构公开镜像（无需登录即可匿名拉取）：

- **Tag 规则**：正式稳定版（如 `v1.1.0`）同步推送 `:1.1.0`、`:1.1`、`:1` 与 `:latest`；预发版（如 `v1.2.0-rc.1`）仅推送 `:1.2.0-rc.1`，绝不覆写任何浮动稳定标签；
- **全量制品总览**：见 [下载、安装与官方制品仓库](../reference/packages-and-releases.md)。

```bash
# GitHub Container Registry（海外与 CI 环境推荐）
docker pull ghcr.io/atengk/ateng-job-server:1.1.0

# 阿里云容器镜像服务 ACR（国内网络加速推荐）
docker pull registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:1.1.0

# 核验多架构索引（确认同时包含 linux/amd64 与 linux/arm64）
docker buildx imagetools inspect ghcr.io/atengk/ateng-job-server:1.1.0
```

镜像默认以非 root 用户 `10001` 运行，工作目录为 `/app`，内置 `./drivers` 与 `./plugins` 两个外置扩展目录（默认对应相对路径 `-Dloader.path=./drivers,./plugins`，可通过 `LOADER_PATH` 覆盖）；容器挂载宿主机目录即可无痛加载 MySQL / MariaDB / 达梦 DM8 / 人大金仓 / Oracle JDBC 驱动、自定义 `SqlDialectProvider` SPI JAR 及三方扩展插件。

### 单容器快速直启（连接已有 PostgreSQL）

如果已有现成数据库、只想先用单个容器拉起控制台体验，可直接执行：

```bash
docker run -d --name ateng-job-server \
  -p 8080:8080 \
  -e SPRING_DATASOURCE_URL="jdbc:postgresql://10.0.0.10:5432/ateng_job" \
  -e SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
  -e SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
  -e ATENG_JOB_SERVER_AUTH_MODE="ACCESS_TOKEN" \
  -e ATENG_JOB_SERVER_STATIC_TOKEN="YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
  -v "$(pwd)/drivers:/app/drivers:ro" \
  ghcr.io/atengk/ateng-job-server:1.1.0
```

## 2. 一键启动单机与双副本 Nginx SSE 集群

仓库 [`deploy/docker/`](https://github.com/atengk/ateng-job/tree/main/deploy/docker) 已内置环境变量模板、单机 Compose 与双副本 Active-Active Nginx 集群编排文件：

```bash
# 1. 复制环境变量模板并替换占位凭据（严禁将 .env 提交至 Git）
cp deploy/docker/.env.example deploy/docker/.env

# 2. 单机部署（PostgreSQL 16 + 单副本 ateng-job-server）
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.yml up -d

# 3. 双副本 Active-Active 集群 + Nginx 负载均衡（内置 proxy_buffering off 保障 SSE 不断链）
docker compose --env-file deploy/docker/.env -f deploy/docker/docker-compose.cluster.yml up -d
```

### 开箱支持的 `.env` 变量（`deploy/docker/.env.example`）

以下 7 项核心变量由官方 `docker-compose.yml` 与 `docker-compose.cluster.yml` 原生引用（两套编排均默认开启 `ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN`，以 `ATENG_JOB_SERVER_STATIC_TOKEN` 作引导根令牌开箱启用「访问令牌」管理菜单与多副本 0 秒吊销；纯无表场景可将 `ATENG_JOB_SERVER_AUTH_MODE` 覆写为 `STATIC_TOKEN`）：

```bash
# 镜像地址（国内环境可替换为 registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:1.1.0）
ATENG_JOB_IMAGE=ghcr.io/atengk/ateng-job-server:1.1.0
POSTGRES_DB=ateng_job
POSTGRES_USER=ateng_job
POSTGRES_PASSWORD=YOUR_DB_PASSWORD
ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN
ATENG_JOB_SERVER_STATIC_TOKEN=YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS
ATENG_JOB_SERVER_HOST_PORT=8080
```

> 双副本集群内置 [`deploy/docker/nginx.cluster.conf`](https://github.com/atengk/ateng-job/blob/main/deploy/docker/nginx.cluster.conf)，已为 `/api/v1/executions/*/logs/stream` 关闭响应缓冲（`proxy_buffering off` / `proxy_cache off`、`proxy_read_timeout 3600s`）护航 SSE 实时日志流，同时为 `/internal/worker/` 跨库长轮询预置 `proxy_read_timeout 90s`、`client_max_body_size 10m` 与上游故障自动摘除切流。`deploy/docker/.env.example` 与两套 Compose 编排保持对既有变量 100% 向后兼容，并增量预置 `/internal/worker/*` 独立机器鉴权、Redis 唤醒、Loki/S3/ES/ClickHouse 日志、CEL 沙箱与 4 类旁路事件插件环境变量（默认全关，按需开启）；如需一键拉起完整分布式演示环境，请参阅 [跨库云原生分布式集群实战](./distributed-cluster.md) 或 [M3 编排与全局检索集群实战](./m3-orchestration.md)。

### 挂载外置 JDBC 驱动或自定义方言 JAR

如需在容器中连接非 PostgreSQL 数据库或使用自定义 `SqlDialectProvider` SPI JAR，只需在 Compose 服务下增加卷挂载与方言环境变量：

```yaml
services:
  ateng-job-server:
    image: ${ATENG_JOB_IMAGE}
    environment:
      SPRING_DATASOURCE_URL: jdbc:mysql://mysql:3306/ateng_job?useUnicode=true&characterEncoding=utf8
      SPRING_DATASOURCE_USERNAME: YOUR_DB_USER
      SPRING_DATASOURCE_PASSWORD: YOUR_DB_PASSWORD
      ATENG_JOB_STORAGE_DIALECT: mysql
    volumes:
      - ./drivers:/app/drivers:ro
```

## 3. 实测探针、鉴权与集群验证输出

以下为在 PostgreSQL 16 + 双副本 Nginx 集群（`docker-compose.cluster.yml`）上的实跑核验结果：

```bash
# 健康与就绪探针
curl -s http://127.0.0.1:8080/actuator/health/liveness
curl -s http://127.0.0.1:8080/actuator/health/readiness

# Prometheus 监控指标
curl -s http://127.0.0.1:8080/actuator/prometheus | grep "^ateng_job_" | head -n 5

# 校验无令牌拦截与带令牌放行
curl -i -s http://127.0.0.1:8080/ateng-job/api/v1/bootstrap | head -n 1
curl -s -H "Authorization: Bearer YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS" \
  http://127.0.0.1:8080/ateng-job/api/v1/nodes
```

预期实测结果：
- `GET /actuator/health/liveness` → `200 {"status":"UP"}`
- `GET /actuator/health/readiness` → `200 {"status":"UP"}`（综合 `readinessState`、`db` 与 `atengJobEngine`）
- `GET /actuator/prometheus` → `200`（包含 `ateng_job_*` 核心调度与执行指标）
- `GET /ateng-job/` → `200`（返回内置 React 19 控制台 SPA；默认 `ACCESS_TOKEN` 模式下通过 `<meta name="ateng-job-auth-mode" content="server-access-token" />` 零 401 噪音直达访问令牌解锁页）
- 未携带令牌访问 `GET /ateng-job/api/v1/bootstrap` → `401`
- 携带引导根令牌访问 `GET /ateng-job/api/v1/bootstrap` → `200`（`authMode: "server-access-token"`，`capabilities.accessTokens: true`）
- 携带引导根令牌访问 `GET /ateng-job/api/v1/access-tokens` → `200`（`currentIsBootstrapRoot: true`）
- 双副本集群 `GET /ateng-job/api/v1/nodes` → 返回 2 个 `ONLINE` 节点（`server-node-1`、`server-node-2`，角色 `["SCHEDULER","CONSOLE"]`）

## 下一步：接入业务执行端（Worker-Only）

容器拉起独立 `ateng-job-server` 后，业务应用无需填写服务端 URL，直接连接同一关系数据库并开启纯 Worker 角色（`scheduler=false, worker=true, console=false`）即可注册 `@AtengJob` 并消费任务，完整配置见 [独立 `ateng-job-server` 如何接入业务执行端](./index.md#独立-ateng-job-server-如何接入业务执行端-worker-only)。
