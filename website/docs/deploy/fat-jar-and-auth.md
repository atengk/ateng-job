# Fat Jar 部署与独立鉴权安全

> **场景痛点**：团队希望无需自建 Spring Boot 宿主工程，即可在物理机或虚拟机上用一条命令拉起带现代控制台的独立调度服务 `ateng-job-server`，同时按需外挂信创/商业 JDBC 驱动或自定义方言 JAR，并解决生产环境无账号表下的安全认证与网关免登问题。

## 1. 获取可执行 Fat Jar 与 SHA-256 校验

`ateng-job-server` 采用 Spring Boot `ZIP`（`PropertiesLauncher`）布局打包，内置已完成联编的 React 19 控制台静态 SPA、`/ateng-job/embed-sdk.js` 与全部 **10 个 M2/M3 官方中间件及表达式插件**（Redis 无状态 Pub/Sub 唤醒、Grafana Loki 3.0+ 日志、S3/MinIO 热缓冷归日志、Elasticsearch/OpenSearch 全文检索日志、ClickHouse 列存检索日志、Webhook / Kafka / RabbitMQ / RocketMQ 5.x 旁路事件、`cel-java` 沙箱条件引擎及内置 `HttpJob`，**默认全部处于关闭态**，仅凭标准 `ATENG_JOB_*` 环境变量即可按需组合激活，四款外置日志插件任意同时开启两个及以上时启动期自动快速失败），并支持启动期通过相对路径 `-Dloader.path=./drivers,./plugins` 动态加载外置 JDBC 驱动与外部 `SqlDialectProvider` SPI 插件 JAR，无需重新打 Fat Jar。

### 直接下载官方预编译制品（推荐）

前往 [GitHub Releases](https://github.com/atengk/ateng-job/releases) 下载目标版本的 `ateng-job-server-<version>.jar` 与 `checksums.txt`（如需体验预发版可替换对应 `-rc.x` 版本号），并执行三端 SHA-256 完整性校验：

::: code-group

```bash [Linux (bash)]
VERSION="0.3.0"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/ateng-job-server-${VERSION}.jar"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/checksums.txt"
sha256sum -c checksums.txt
```

```bash [macOS (zsh / bash)]
VERSION="0.3.0"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/ateng-job-server-${VERSION}.jar"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/checksums.txt"
shasum -a 256 -c checksums.txt
```

```powershell [Windows (PowerShell)]
$Version = "0.3.0"
Invoke-WebRequest "https://github.com/atengk/ateng-job/releases/download/v$Version/ateng-job-server-$Version.jar" -OutFile "ateng-job-server-$Version.jar"
Invoke-WebRequest "https://github.com/atengk/ateng-job/releases/download/v$Version/checksums.txt" -OutFile "checksums.txt"
$expected = (Get-Content .\checksums.txt | Select-Object -First 1).Split()[0].ToLower()
$actual = (Get-FileHash ".\ateng-job-server-$Version.jar" -Algorithm SHA256).Hash.ToLower()
if ($actual -ne $expected) { throw "SHA-256 校验失败: actual=$actual expected=$expected" }
Write-Host "ateng-job-server-$Version.jar: OK ($actual)"
```

:::

### 从源码自行构建（定制开发或离线二次打包）

```bash
# 打包内置 React 19 控制台静态资源的 Fat Jar，并自动生成 checksums.txt
./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests

# 校验产物 SHA-256 完整性
(cd ateng-job-server/target && sha256sum -c checksums.txt)
```

> 全部 5 类官方分发仓库总览（含 Maven Central / npm / Docker / Helm OCI）见 [下载、安装与官方制品仓库](../reference/packages-and-releases.md)。

## 2. 外置驱动、自定义方言与生产启动命令

将目标数据库 JDBC 驱动（MySQL 8 / MariaDB / 达梦 DM8 / 人大金仓 / Oracle 等）及可选自定义方言扩展 JAR 放入 `./drivers`（三方扩展插件放入 `./plugins`）后，使用相对路径 `-Dloader.path=./drivers,./plugins` 启动：

```bash
# 生产示例：连接 PostgreSQL 16 + 启用 ACCESS_TOKEN 托管令牌模式（纯无表可改为 STATIC_TOKEN） + 生产关闭自动建表
SPRING_DATASOURCE_URL="jdbc:postgresql://10.0.0.10:5432/ateng_job" \
SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
ATENG_JOB_STORAGE_DIALECT="auto" \
ATENG_JOB_SCHEMA_AUTO_MIGRATE="false" \
ATENG_JOB_NODE_ID="job-server-01" \
ATENG_JOB_SERVER_AUTH_MODE="ACCESS_TOKEN" \
ATENG_JOB_SERVER_STATIC_TOKEN="YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-0.3.0.jar
```

> 默认内置的 H2 内存库仅用于本地快速评估；访问根路径 `http://127.0.0.1:8080/` 会自动由 `ServerRootRedirectController` 302 重定向至 `${basePath}/`（默认 `/ateng-job/`）。若目标库为内置 8 库之外的协议兼容库（如 TiDB、OceanBase MySQL 模式、GaussDB），可将 `ATENG_JOB_STORAGE_DIALECT` 显式设为 `mysql` / `postgresql` / `oracle` / `ansi` 或放入自定义方言 JAR（详见 [多库方言、扩展与 DBA 运维](../guide/databases-and-dba.md)）。全量服务端环境变量映射见 [全量配置参考](../reference/configuration.md#_6-独立服务端-ateng-job-server-完整环境变量映射表)。

## 3. 独立服务端五态轻鉴权模式（零用户/RBAC 红线）

`ateng-job-server` 延续「永不自建用户、密码与角色 RBAC 体系」架构红线，通过 `ATENG_JOB_SERVER_AUTH_MODE` 提供五态轻鉴权（详见 [ADR-0014](https://github.com/atengk/ateng-job/blob/main/docs/adr/0014-server-managed-access-tokens-and-zero-user-boundary.md)）：

| 模式（`ATENG_JOB_SERVER_AUTH_MODE`） | 行为机制与适用场景 |
| :--- | :--- |
| **`NONE`** | 仅限本地评估；启动时输出醒目 `[SECURITY WARNING]` 横幅，**严禁用于生产** |
| **`STATIC_TOKEN`** | 纯无表环境变量单令牌模式，常量时间比对校验 `Authorization: Bearer` 令牌；未配置令牌时启动直接快速失败 |
| **`ACCESS_TOKEN`** | **无前置网关分级运维与公网只读体验推荐**：保留必填环境变量引导根令牌（`ATENG_JOB_SERVER_STATIC_TOKEN`）防锁死，同时通过 `ateng-job-server` 专属单表 `ateng_job_access_token`（`SERVER_AUTH_V001`，纯嵌入式业务库零新增）与独立控制台「访问令牌」菜单实现免重启签发 `ajk_` 令牌、细粒度 6 项权限裁剪、`WorkerGroup` 数据域限定、有效期控制与多副本 0 秒吊销 |
| **`TRUSTED_HEADER`** | 面向企业级生产 SSO 部署，配合前置认证网关（Nginx + OAuth2 Proxy / Envoy / APISIX / Kong）透传用户身份、细粒度 6 项权限原子、`WorkerGroup` 数据域、租户标识与动态可用租户清单（`X-Forwarded-Available-Tenants`），支持共享密钥防绕过伪造 |
| **`TRUSTED_HEADER_OR_ACCESS_TOKEN`** | **网关嵌入与独立运维直连并存推荐**：单实例同时承接前置可信 BFF/SSO 反代流量与直连托管 `ajk_` 令牌流量；启动期强制 `ATENG_JOB_SERVER_STATIC_TOKEN` 与 `ATENG_JOB_SERVER_TRUSTED_SECRET` 双非空 Fail-Fast，请求期按代理共享密钥头是否存在不可逆分流，代理分支恒禁用令牌管理权，令牌分支恒忽略入站 `X-Forwarded-Tenant` / `X-Forwarded-Available-Tenants` |

### 独立控制台 `STATIC_TOKEN` / `ACCESS_TOKEN` 浏览器访问令牌解锁机制

当独立部署开启 `STATIC_TOKEN` 或 `ACCESS_TOKEN` 后，直接在浏览器访问 `https://jobs.example.com/ateng-job/` 时：

1. 服务端渲染 `/ateng-job/` 入口 HTML 时自动注入 `<meta name="ateng-job-auth-mode" content="server-static-token" />` 或 `server-access-token`；React 19 控制台初始化阶段读取该元数据，若识别为独立访问且本地尚无令牌，直接展示专用**「访问令牌解锁」**表单，首屏免发未认证 `/bootstrap` 请求（零 `401` 网络报错噪音）；
2. 使用方输入引导根令牌或受限托管 `ajk_` 令牌解锁后，令牌**默认仅驻留当前页面内存闭包**（绝不写入 `localStorage`、不写入 Cookie、不透传 URL Query）；如希望刷新当前标签页不重复输入，可显式勾选「仅在当前标签页记住（使用 `sessionStorage`）」；
3. 顶部栏同步提供「退出/切换令牌」按钮，一键清空内存与 `sessionStorage` 凭证并回到锁定页；若登录的是只读或受限工作组令牌，顶栏自动呈现「只读」与工作组范围徽标，控制台写按钮自动隐藏；若后续令牌过期或被吊销，控制面返回 `401 UNAUTHORIZED` 后自动回落至解锁页提示重新输入。

### `ACCESS_TOKEN` 模式：零网关公网只读体验与值班运维分离

> **场景痛点**：团队希望裸跑单个或多个 `ateng-job-server`（无前置认证网关），同时向外部体验者或值班人员分发只读/受限 `WorkerGroup` 凭据，且无需改配置文件重启即可随时调整权限或一键吊销。

#### `ACCESS_TOKEN` 全生命周期与多副本 0 秒吊销流程

```mermaid
sequenceDiagram
    autonumber
    participant Admin as 管理员 (引导根令牌 / 令牌管理员)
    participant Browser as 体验者 / 值班浏览器
    participant Server as ateng-job-server 多副本
    participant DB as RDBMS (ateng_job_access_token)

    Admin->>Server: POST /api/v1/access-tokens (权限子集 + allowedWorkerGroups + 有效期)
    Server->>Server: 生成 256-bit 高熵 ajk_ 明文 + SHA-256 哈希
    Server->>DB: INSERT token_prefix + UNIQUE(token_hash) + 元数据（不存明文）
    Server-->>Admin: 201 一次性返回 plainTextToken（关闭弹窗后永久不可再查）

    Browser->>Server: 打开 /ateng-job/，读取 meta="server-access-token" 直达解锁页
    Browser->>Server: 提交 ajk_ 令牌 → GET /api/v1/bootstrap（仅存内存闭包）
    Server->>DB: 按 UNIQUE(token_hash) 亚毫秒直查（零本地状态缓存）
    DB-->>Server: 命中 ACTIVE 未过期记录，节流刷新 last_used_at（5 分钟）
    Server-->>Browser: 200 下发裁剪后权限 + allowedWorkerGroups（顶栏展示只读/工作组徽标）

    Admin->>Server: POST /api/v1/access-tokens/{id}/revoke
    Server->>DB: UPDATE revoked_at = NOW(), revoked_by = principalId
    Server-->>Admin: 200 永久吊销留痕（多副本 0 秒全局失效）

    Browser->>Server: 任意后续控制面请求携已吊销令牌
    Server->>DB: UNIQUE(token_hash) 直查发现 revoked_at != NULL
    Server-->>Browser: 401 UNAUTHORIZED → 自动清空本地凭据并回落令牌解锁页
```

#### 第一步：以 `ACCESS_TOKEN` 模式启动服务端

```bash
SPRING_DATASOURCE_URL="jdbc:postgresql://10.0.0.10:5432/ateng_job" \
SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
ATENG_JOB_SERVER_AUTH_MODE="ACCESS_TOKEN" \
ATENG_JOB_SERVER_STATIC_TOKEN="YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-0.3.0.jar
```

> 若生产环境关闭了 `ATENG_JOB_SCHEMA_AUTO_MIGRATE=false`，请提前使用 `bash scripts/export-ddl.sh --dialect postgresql --include-server-auth --out ./ddl`（或单版本 `--version SERVER_AUTH_V001`）导出专属建表 SQL 交 DBA 审批执行；嵌入式 `ateng-job-spring-boot-starter` 业务库无需执行此表。

#### 第二步：通过控制台「访问令牌」菜单或 REST API 签发与吊销分级凭据

使用引导根令牌登录独立控制台后，左侧「基础设施 → 访问令牌」菜单自动出现（嵌入式部署、`?embed=1` 嵌入态及无令牌管理权的普通令牌均自动隐藏）。也可通过 REST API 自动化签发只读体验令牌：

```bash
# 1. 使用引导根令牌签发一条限定 demo 工作组的只读体验令牌（返回 ajk_ 明文仅展示一次）
curl -s -X POST "http://127.0.0.1:8080/ateng-job/api/v1/access-tokens" \
  -H "Authorization: Bearer YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
  -H "Content-Type: application/json" \
  -d '{
    "principalId": "demo-viewer",
    "displayName": "Public Demo Viewer",
    "permissions": ["ateng-job:read", "ateng-job:log:read"],
    "allowedWorkerGroups": ["demo"],
    "canManageTokens": false,
    "description": "公网只读体验凭据"
  }'

# 2. 使用签发得到的只读令牌调用 /bootstrap（验证权限裁剪与 capabilities.accessTokens=false）
curl -s -H "Authorization: Bearer YOUR_ISSUED_AJK_ACCESS_TOKEN" \
  "http://127.0.0.1:8080/ateng-job/api/v1/bootstrap"

# 3. 吊销指定令牌（多副本集群 0 秒全局失效，保留吊销审计留痕）
curl -s -X POST "http://127.0.0.1:8080/ateng-job/api/v1/access-tokens/<TOKEN_ID>/revoke" \
  -H "Authorization: Bearer YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS"
```

预期安全与运行形态：
- 签发响应返回 `201 Created` 与一次性 `plainTextToken`（`ajk_` 前缀 256-bit 高熵串），数据库仅存前 12 字符公开前缀与 `UNIQUE(token_hash)` SHA-256 哈希；
- 只读令牌访问 `/bootstrap` 返回 `permissions: ["ateng-job:log:read","ateng-job:read"]`、`allowedWorkerGroups: ["demo"]` 与 `capabilities.accessTokens: false`；调用写接口返回 `403 PERMISSION_DENIED`，越权访问其他工作组返回 `403 WORKER_GROUP_FORBIDDEN`，访问 `/api/v1/access-tokens` 返回 `403 ACCESS_TOKEN_MANAGE_FORBIDDEN`；
- 仅同时具备全部 6 项 `JobPermission` 且不限工作组的全局运维令牌可勾选 `canManageTokens=true`，且非根令牌管理员禁止自吊销、取消自身管理权或操作引导根令牌；
- 在 `ACCESS_TOKEN`、`STATIC_TOKEN` 或复合模式的直连令牌通道下，即使开启了 `ATENG_JOB_SERVER_MULTI_TENANT_ENABLED=true`，服务端也会自动忽略入站 `X-Forwarded-Tenant` 与 `X-Forwarded-Available-Tenants` 并默认落入 `default` 域（仅持有 `ateng-job:tenant:admin` 的令牌可经租户覆盖头切换租户），从根源消除无前置网关直连伪造代理租户头的风险。

### `TRUSTED_HEADER_OR_ACCESS_TOKEN` 复合模式与动态可用租户清单

> **场景痛点**：同一套 `ateng-job-server` 实例既要经宿主多租户 BFF 反代嵌入业务后台（且 SaaS 租户动态增删，不便重启改静态环境变量），又要允许运维/值班或公开只读演示直接持 `ajk_` 令牌打开控制台。

```bash
ATENG_JOB_SERVER_AUTH_MODE="TRUSTED_HEADER_OR_ACCESS_TOKEN" \
ATENG_JOB_SERVER_STATIC_TOKEN="YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
ATENG_JOB_SERVER_TRUSTED_SECRET="YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS" \
ATENG_JOB_SERVER_MULTI_TENANT_ENABLED="true" \
ATENG_JOB_SERVER_TRUSTED_AVAILABLE_TENANTS_HEADER="X-Forwarded-Available-Tenants" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-0.3.0.jar
```

预期运行与安全形态：
- **可信代理分流**：携带 `X-Ateng-Job-Proxy-Secret` 即不可逆锁定在 `TRUSTED_HEADER` 分支（错密钥或缺失 `X-Forwarded-User` 直接 `401`，绝不降级到 `ACCESS_TOKEN`）；认证通过后 `capabilities.accessTokens` 恒为 `false`，杜绝代理流量越权操作托管令牌；对持有 `ateng-job:tenant:admin` 的超管请求，服务端将 `X-Forwarded-Available-Tenants`（逗号分隔、单值 `≤ 64` 字符、去重上限 `500` 条）与静态配置及库内已有租户合并返回；
- **直连令牌分流**：未携带 `X-Ateng-Job-Proxy-Secret` 时走 `ACCESS_TOKEN` 分支，强制忽略入站 `X-Forwarded-Tenant` / `X-Forwarded-Available-Tenants`；非嵌入独立访问控制台时先执行单次 `/bootstrap` 探测，兼顾前置网关全屏免登（`200`）与无代理直连切入令牌解锁页（单次 `401` 不重试）。

<DocShot
  src="/images/screenshots/standalone-token-unlock.png"
  alt="独立部署 STATIC_TOKEN / ACCESS_TOKEN 访问令牌解锁页"
  caption="图 1：独立服务端开启 STATIC_TOKEN 或 ACCESS_TOKEN 后，控制台读取服务端注入的 ateng-job-auth-mode 元数据直接展示的访问令牌解锁页（默认仅存内存闭包，可选当前标签页 sessionStorage）"
/>

<DocShot
  src="/images/screenshots/access-tokens-light.png"
  dark-src="/images/screenshots/access-tokens-dark.png"
  alt="独立服务端 ACCESS_TOKEN 访问令牌管理控制台视图（亮/暗双主题）"
  caption="图 2：引导根令牌解锁后自动出现的「访问令牌」管理视图——含环境变量引导根令牌保护卡与多态托管令牌列表（亮/暗双主题）"
/>

<DocShot
  src="/images/screenshots/access-token-reveal-dialog.png"
  alt="签发访问令牌一次性明文展示弹窗"
  caption="图 3：签发托管访问令牌后的一次性明文弹窗——ajk_ 明文仅展示这一次，服务端数据库仅持久化 SHA-256 哈希"
/>

<DocShot
  src="/images/screenshots/readonly-scoped-topbar.png"
  alt="受限只读令牌登录后的控制台顶栏徽标与权限裁剪"
  caption="图 4：使用 demo-viewer 只读令牌解锁后——顶栏自动点亮「只读」与「组: demo」徽标、隐藏「访问令牌」入口并锁定全部写操作"
/>

## 4. 生产推荐：Nginx + OAuth2 Proxy `TRUSTED_HEADER` 完整配置范例

在具备企业 SSO（OIDC / Keycloak / Authing / 飞书 / 企微 / LDAP）的生产环境中，强烈推荐使用 `TRUSTED_HEADER` 模式，将认证与 RBAC 统一交给前置网关，同时通过**共享密钥 + 内网隔离**防止请求头伪造。

### 第一步：启动 `ateng-job-server`（仅监听内网地址）

```bash
SERVER_ADDRESS="127.0.0.1" \
SERVER_PORT="8080" \
SPRING_DATASOURCE_URL="jdbc:postgresql://10.0.0.10:5432/ateng_job" \
SPRING_DATASOURCE_USERNAME="YOUR_DB_USER" \
SPRING_DATASOURCE_PASSWORD="YOUR_DB_PASSWORD" \
ATENG_JOB_SERVER_AUTH_MODE="TRUSTED_HEADER" \
ATENG_JOB_SERVER_TRUSTED_USER_HEADER="X-Forwarded-User" \
ATENG_JOB_SERVER_TRUSTED_DISPLAY_NAME_HEADER="X-Forwarded-User-Name" \
ATENG_JOB_SERVER_TRUSTED_PERMISSIONS_HEADER="X-Forwarded-Permissions" \
ATENG_JOB_SERVER_TRUSTED_WORKER_GROUPS_HEADER="X-Forwarded-Worker-Groups" \
ATENG_JOB_SERVER_TRUSTED_TENANT_HEADER="X-Forwarded-Tenant" \
ATENG_JOB_SERVER_TRUSTED_SECRET_HEADER="X-Ateng-Job-Proxy-Secret" \
ATENG_JOB_SERVER_TRUSTED_SECRET="YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-0.3.0.jar
```

### 第二步：Nginx + `oauth2-proxy` 反向代理配置（含 SSE 长连接保障）

```nginx
upstream ateng_job_upstream {
    server 127.0.0.1:8080;
    keepalive 32;
}

server {
    listen 443 ssl http2;
    server_name jobs.example.com;

    # TLS 证书配置略（生产务必启用 HTTPS）

    # 1. OAuth2 Proxy 认证子请求入口
    location = /oauth2/auth {
        internal;
        proxy_pass http://127.0.0.1:4180/oauth2/auth;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-Uri $request_uri;
        proxy_set_header Content-Length "";
        proxy_pass_request_body off;
    }

    location /oauth2/ {
        proxy_pass http://127.0.0.1:4180;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-Proto $scheme;
    }

    # 2. AtengJob 控制台与控制面 API / SSE 路由
    location /ateng-job/ {
        auth_request /oauth2/auth;
        error_page 401 = /oauth2/sign_in?rd=$escaped_request_uri;

        # 提取 OAuth2 Proxy 验签后的用户与组声明（严禁直接透传客户端原始同名头）
        auth_request_set $auth_user $upstream_http_x_auth_request_user;
        auth_request_set $auth_email $upstream_http_x_auth_request_email;
        auth_request_set $auth_groups $upstream_http_x_auth_request_groups;

        proxy_pass http://ateng_job_upstream;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        # 覆盖写入可信身份、权限原子与共享密钥（阻断客户端伪造；生产可用 Nginx map 按 $auth_groups 动态映射权限与工作组）
        proxy_set_header X-Forwarded-User $auth_user;
        proxy_set_header X-Forwarded-User-Name $auth_email;
        proxy_set_header X-Forwarded-Permissions "ateng-job:read,ateng-job:log:read,ateng-job:execution:trigger";
        proxy_set_header X-Forwarded-Worker-Groups "orders,billing";
        proxy_set_header X-Forwarded-Tenant "default";
        proxy_set_header X-Ateng-Job-Proxy-Secret "YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS";

        # 保障原生 SSE 实时日志流零缓冲、不断链
        proxy_buffering off;
        proxy_cache off;
        proxy_read_timeout 3600s;
    }
}
```

::: warning `TRUSTED_HEADER` 两条安全铁律
1. **必须隔离直连并覆写请求头**：`ateng-job-server` 端口仅允许前置网关内网访问，且 Nginx 必须显式覆写所有 `X-Forwarded-*` 与 `X-Ateng-Job-Proxy-Secret` 请求头；
2. **显式空值绝不回退默认权限**：当网关显式传递了 `X-Forwarded-Permissions` 但内容为空或全为非法值时，后端将其解析为**空权限集合**（全部写/读接口返回 `403`），绝不静默回退到 `default-permissions`。
:::

## 5. 预期验证响应

启动完成后执行以下最小验证命令：

```bash
# 1. 存活与就绪探针
curl -s http://127.0.0.1:8080/actuator/health/readiness

# 2. ACCESS_TOKEN / STATIC_TOKEN 模式：未携带令牌返回 401，携带合法令牌返回 200
curl -i -s http://127.0.0.1:8080/ateng-job/api/v1/bootstrap | head -n 1
curl -s -H "Authorization: Bearer YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
  http://127.0.0.1:8080/ateng-job/api/v1/bootstrap
# ACCESS_TOKEN 模式下使用引导根令牌查询托管令牌列表（返回 currentIsBootstrapRoot: true）
curl -s -H "Authorization: Bearer YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \
  http://127.0.0.1:8080/ateng-job/api/v1/access-tokens

# 3. TRUSTED_HEADER 模式：缺少共享密钥返回 401，携带合法可信头与共享密钥返回 200
curl -i -s -H "X-Forwarded-User: ops-alice" \
  http://127.0.0.1:8080/ateng-job/api/v1/bootstrap | head -n 1
curl -s \
  -H "X-Forwarded-User: ops-alice" \
  -H "X-Forwarded-Permissions: ateng-job:read,ateng-job:log:read" \
  -H "X-Ateng-Job-Proxy-Secret: YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS" \
  http://127.0.0.1:8080/ateng-job/api/v1/bootstrap
```

预期形态：
- `/actuator/health/readiness` 返回 `200 {"status":"UP"}`（综合 `readinessState`、`db` 与 `atengJobEngine`；其中 `AtengJobEngineHealthIndicator` 暴露 `nodeId`、`workerGroup`、`roles`、`activeExecutions`、`maxConcurrency`、`authMode` 及 `plugins` 激活插件摘要，引擎停机或未就绪时返回 `OUT_OF_SERVICE`）；
- 未认证或共享密钥不匹配返回 `401 application/problem+json`（`code: "UNAUTHORIZED"`）；
- 认证通过返回 `200`，JSON 中准确包含当前主体 `principal.id`、`principal.permissions`、`principal.allowedWorkerGroups`、`tenantScope.current`、`capabilities.accessTokens` 与 `authMode`（`server-static-token`、`server-access-token` 或 `server-trusted-header`）。

## 6. 跨库远程执行节点 `/internal/worker/*` 独立机器鉴权

> **场景痛点**：跨库微服务执行节点与人类运维控制台分属不同的信任域，混用人机令牌会放大凭据泄露面并丧失工作组隔离。`ateng-job-server` 为 `/internal/worker/*` 非阻塞长轮询端点提供与人机控制台完全隔离的三态机器鉴权。

| 模式（`ATENG_JOB_SERVER_WORKER_AUTH_MODE`） | 安全语义与适用场景 |
| :--- | :--- |
| **`NONE`** | 仅限本地开发体验；启动输出显著 `[SECURITY WARNING]` 横幅，**严禁暴露至生产** |
| **`STATIC_TOKEN`** | 校验独立机器 `Authorization: Bearer` 令牌（绝不接受人机控制台令牌，反之亦然）；令牌为空启动快速失败 |
| **`HMAC_SHA256`**（生产推荐） | 校验请求方法、标准路径、`X-Ateng-Worker-Timestamp` 防重放时间窗、`X-Ateng-Worker-Nonce` 有界去重、`X-Ateng-Worker-Group` 与原始请求体 SHA-256 摘要签名；支持按 `WorkerGroup` 独立配置密钥并强核验目标载荷与执行归属工作组，越权立即返回 `403 WORKER_GROUP_FORBIDDEN` |

生产推荐按 `WorkerGroup` 独立下发 HMAC 密钥启动中心（`WorkerGroup` 推荐使用小写短横线 kebab-case，含连字符组名如 `combo-workers` 可直接通过大写下划线环境变量注入）：

```bash
ATENG_JOB_SERVER_AUTH_MODE="TRUSTED_HEADER" \
ATENG_JOB_SERVER_TRUSTED_SECRET="YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS" \
ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED="true" \
ATENG_JOB_SERVER_WORKER_AUTH_MODE="HMAC_SHA256" \
ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_ORDERS="YOUR_ORDERS_HMAC_SECRET_MIN_32_CHARS" \
ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_BILLING="YOUR_BILLING_HMAC_SECRET_MIN_32_CHARS" \
ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS="YOUR_COMBO_WORKERS_HMAC_SECRET_MIN_32_CHARS" \
ATENG_JOB_SERVER_WORKER_TRANSPORT_DEFAULT_LONG_POLL_WAIT="20s" \
ATENG_JOB_SERVER_WORKER_TRANSPORT_MAX_LONG_POLL_WAIT="30s" \
java -Dloader.path=./drivers,./plugins -jar ateng-job-server-0.3.0.jar
```

> **含连字符与特殊字符 `WorkerGroup` 映射边界**：
> - `ATENG_JOB_SERVER_WORKER_AUTH_HMAC_GROUP_SECRETS_COMBO_WORKERS` 会优先绑定原小写键 `combo_workers`，并在 `combo-workers` 未被精确配置占用时自动补充连字符别名 `combo-workers`（`combo-workers` 与 `combo_workers` 均可用该密钥通过验签，未配置组仍返回 `403 WORKER_GROUP_FORBIDDEN`）；
> - 优先级严格遵循 `规范属性精确键（YAML / CLI / SPRING_APPLICATION_JSON） > 环境变量原键 > 环境变量连字符别名`，请勿在同一工作组同时混配 `application.yml` 与环境变量；当原键被规范属性显式覆盖时，对应环境变量的连字符别名也会同步跳过以防旧密钥残留；
> - 请避免在同一集群混用仅 `_`/`-` 不同的两个工作组名；若确需精确隔离，或组名含大写字母、点号、混合 `_` 与 `-`，统一改用 YAML 或 `SPRING_APPLICATION_JSON` 传入精确 Map 键：
>   ```bash
>   SPRING_APPLICATION_JSON='{"ateng":{"job":{"server":{"worker-auth":{"hmac":{"group-secrets":{"combo-workers":"YOUR_COMBO_WORKERS_HMAC_SECRET_MIN_32_CHARS"}}}}}}}'
>   ```

预期安全边界验证：
- 使用控制台人机令牌请求 `/internal/worker/claim` 返回 `401 UNAUTHORIZED`；使用机器凭证请求 `/ateng-job/api/v1/bootstrap` 同样返回 `401 UNAUTHORIZED`；
- 使用 `orders` 组密钥尝试认领或结算 `billing` 组执行实例返回 `403 {"code":"WORKER_GROUP_FORBIDDEN"}`；使用 `combo-workers` 组密钥可正常注册处理器并认领 `combo-workers` 任务；
- 篡改报文返回 `401 AUTH_INVALID_SIGNATURE`，过期时间戳返回 `401 AUTH_TIMESTAMP_EXPIRED`，重复 Nonce 重放返回 `401 AUTH_NONCE_REPLAYED`。

## 下一步：接入业务执行端（Worker-Only）

独立 `ateng-job-server` 默认仅承担调度与控制台（`worker.enabled=false`）。业务微服务无需配置 `server-url`，只需引入 Starter、共享同一数据库并启用纯 Worker 角色即可自动注册 `@AtengJob` 与消费任务，完整配置模板见 [独立 `ateng-job-server` 如何接入业务执行端](./index.md#独立-ateng-job-server-如何接入业务执行端-worker-only)。
