# 下载、安装与官方制品仓库

> **场景痛点**：AtengJob 同时面向 Spring Boot 业务后端、零 DB 跨库微服务、纯 Java 批处理、现代前端门户与云原生运维团队，对外分发 Maven Central 21 个 Java 模块（含 BOM、父 POM、插件父 POM、6 个核心库与 12 个独立可选跨库/中间件/表达式插件模块）、npm 前端嵌入 SDK、可执行 Fat Jar、多架构容器镜像以及 Helm OCI Chart 共 5 类官方制品。本页集中给出全部坐标、官方仓库地址、正式版与预发版切换方法以及完整性校验命令。

## 一、5 大官方制品仓库全景总览

每次打标发版均由 [`.github/workflows/release.yml`](https://github.com/atengk/ateng-job/blob/main/.github/workflows/release.yml) 通过自动化门禁后统一产出并同步至以下 5 个官方分发通道（所有渠道版本号严格对齐）：

| 制品类别 | 坐标 / 镜像名 | 官方仓库地址 | 适用角色与场景 |
| :--- | :--- | :--- | :--- |
| **Java 后端包（21 模块）** | `io.github.atengk:ateng-job-*` | [Maven Central (`io.github.atengk`)](https://central.sonatype.com/namespace/io.github.atengk) | Spring Boot 嵌入式业务、零 DB 跨库微服务 Worker、纯 Java 17 内核与独立可选中间件/表达式插件 |
| **前端免登嵌入 SDK** | `@atengk/job-embed` | [npm (`@atengk/job-embed`)](https://www.npmjs.com/package/@atengk/job-embed) | Vue 3 / React / Angular / TypeScript 宿主门户免登嵌入调度控制台 |
| **独立服务端 Fat Jar** | `ateng-job-server-<version>.jar` + `checksums.txt` | [GitHub Releases](https://github.com/atengk/ateng-job/releases) | 物理机 / 虚拟机一条命令拉起内置全量 10 个 M2/M3 插件的独立调度与编排中心（支持 `-Dloader.path=./drivers,./plugins`） |
| **多架构容器镜像** | `ghcr.io/atengk/ateng-job-server:<version>`<br>`registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:<version>` | [GHCR Packages](https://github.com/atengk/ateng-job/pkgs/container/ateng-job-server) / 阿里云 ACR（国内加速） | `linux/amd64` + `linux/arm64` 双架构 Docker、Compose 与 Kubernetes 部署 |
| **Kubernetes Helm Chart** | `oci://ghcr.io/atengk/charts/ateng-job-server` | [GHCR Helm OCI](https://github.com/atengk/ateng-job/pkgs/container/charts%2Fateng-job-server) | Kubernetes 生产多副本编排、PDB、探针、Ingress SSE 与 Prometheus `ServiceMonitor` |

### 正式稳定版与预发版通道对照

本文档站正文以正式稳定线 **`1.1.0`**（遵循严格 SemVer `1.x` 向后兼容契约，详见 [版本兼容性与支持策略](./compatibility-and-support.md)）说明；如需提前尝鲜预发版（`-rc.x` / `next` 通道），按如下规则替换版本号即可：

| 分发渠道 | 正式稳定版（如 `v1.1.0`） | 预发版通道（如 `v1.2.0-rc.1`） |
| :--- | :--- | :--- |
| **Maven Central** | `<version>1.1.0</version>` | `<version>1.2.0-rc.1</version>` |
| **npm (`@atengk/job-embed`)** | `pnpm add @atengk/job-embed`（`latest` 标签） | `pnpm add @atengk/job-embed@next`（或 `@1.2.0-rc.1`） |
| **GitHub Releases** | [Latest Release](https://github.com/atengk/ateng-job/releases/latest) | [Releases Pre-release](https://github.com/atengk/ateng-job/releases) |
| **Docker 镜像（GHCR / ACR）** | 推送 `:1.1.0`、`:1.1`、`:1` 与 `:latest` | 仅推送 `:1.2.0-rc.1`（绝不覆写任何浮动稳定标签） |
| **Helm OCI Chart** | `--version 1.1.0` | `--version 1.2.0-rc.1` |

---

## 二、后端 Java 包（Maven Central 全 21 模块）

### 1. 核心库与 BOM（8 模块）

AtengJob 遵循三层物理依赖隔离，所有业务 JAR 均纳入 `ateng-job-bom` 统一版本锁定（18 个业务 JAR + 3 个 POM 模块共 21 个发布制品）：

| ArtifactId | 打包类型 | 定位与传递依赖 | 何时需要显式引入 |
| :--- | :---: | :--- | :--- |
| **`ateng-job-bom`** | `pom` | 统一锁定全部核心库与独立插件 JAR 版本（零版本漂移） | **所有 Maven / Gradle 工程强烈推荐首先导入** |
| **`ateng-job-spring-boot-starter`** | `jar` | Spring Boot 3.5 同库嵌入式自动装配入口，传递聚合 `core`/`storage-jdbc`/`engine`/`admin-api`/`ui` | **同库嵌入式 Spring Boot 业务服务只需引入此模块** |
| **`ateng-job-engine`** | `jar` | 纯 Java 17 调度与执行引擎（仅 JDK 17 + `slf4j-api`） | 非 Spring / 纯 Java 17 嵌入式工程 |
| **`ateng-job-storage-jdbc`** | `jar` | 零 ORM 纯 JDBC 存储、12 表幂等迁移器（`V001..V004`）、8 套内置方言与 `SqlDialectProvider` SPI | 纯 Java 工程搭配 `engine` 使用；或开发自定义方言 SPI 插件时声明为 `provided`/`compileOnly` |
| **`ateng-job-core`** | `jar` | 领域模型、6 位 Cron、UUIDv7、`HttpJob`、排除日历与四大核心 SPI | 仅编写公共 API 契约或自定义 SPI 插件时引入 |
| **`ateng-job-admin-api`** | `jar` | WebMVC 控制面 REST/SSE 控制器、RFC 9457 异常映射、`AtengJobAuthProvider` / `TenantScopeResolver` SPI | 仅需自定义装配控制面而脱离默认 Starter 时引入 |
| **`ateng-job-ui`** | `jar` | 单 Jar 静态控制台壳（`META-INF/resources/ateng-job/` 内嵌 SPA 与 `embed-sdk.js`） | 已由 Starter 自动引入；纯接口服务如需剔除前端可在 Starter 中 `<exclusion>` |
| **`ateng-job-parent`** | `pom` | 内部构建父 POM（Enforcer 依赖治理、许可证白名单与发版配置） | 由框架子模块继承，业务工程无需显式声明 |

### 2. 独立可选跨库、云原生中间件与表达式插件（物理隔离零隐式传递）

以下模块全部托管于 `ateng-job-bom` 与聚合父模块 `ateng-job-plugins`（`pom`），绝不经默认嵌入式 Starter 隐式传递；其中全部 **10 个** M2/M3 中间件与表达式插件（Redis 唤醒、Loki/S3/ES/ClickHouse 四日志、4 类旁路事件与 `cel-java` 沙箱）均已预置内置于独立服务端 `ateng-job-server`（默认全关，凭环境变量零重打包按需激活），嵌入式 Spring Boot 工程按需单独声明引入：

| ArtifactId | 接缝 | 核心能力与依赖红线 | 适用场景 |
| :--- | :---: | :--- | :--- |
| **`ateng-job-transport-http`** | 接缝一 | 纯 JDK 17 `HttpClient` 跨库长轮询 `HttpPullTransport` 与远程 `HttpJobClient`（零 Spring/DB/Netty） | 非 Spring 零 DB 跨库纯 Java 执行器 |
| **`ateng-job-worker-spring-boot-starter`** | 接缝一 | 零 `DataSource`/零 Netty Spring Boot 跨库执行端自动装配与 DTO Schema 自动上报 | 独立建库的 Spring Boot 业务微服务接入集中调度中心 |
| **`ateng-job-plugin-wakeup-redis`** | 接缝二 | `Lettuce` (MIT) 无状态 Pub/Sub 唤醒（单机/哨兵/集群/分片广播），宕机静默退回 DB 轮询 | 多副本低延迟唤醒与削减 85%+ DB 空轮询负载 |
| **`ateng-job-plugin-log-loki`** | 接缝三 | 纯 JDK 17 零 SDK 写入 Grafana Loki 3.0+（Structured Metadata + GZIP + WS 实时尾看） | 高频海量日志完全脱离关系主库，对接 Grafana 观测栈 |
| **`ateng-job-plugin-log-s3`** | 接缝三 | 纯 JDK 17 自研 AWS SigV4，短命 JDBC 热缓 + 终态 `.jsonl.gz` 归档与周期兜底补归 | 对接 AWS S3 / MinIO / 阿里云 OSS / 腾讯云 COS 低成本冷归档 |
| **`ateng-job-plugin-log-es`** | 接缝三 | 纯 JDK 17 零 SDK 双兼容 Elasticsearch 8/9 与 OpenSearch 2/3，有界异步 `_bulk` + 跨执行全文检索 | 高频日志剥离主库且需要跨执行全文关键词检索 |
| **`ateng-job-plugin-log-clickhouse`** | 接缝三 | 纯 JDK 17 零 SDK 写入 ClickHouse `MergeTree`（租户/时间分区 + `TTL`），GZIP `JSONEachRow` + `param_*` 防注入跨执行检索 | 海量日志高压缩低成本长期留存且需要跨执行检索 |
| **`ateng-job-plugin-event-webhook`** | 接缝四 | 纯 JDK 17 零 SDK 有界异步背压推送，内置防 SSRF 护栏与 HMAC-SHA256 签名 | 飞书 / 钉钉 / 企业微信 / 内部告警平台实时推送 |
| **`ateng-job-plugin-event-kafka`** | 接缝四 | `kafka-clients` 只读单向终态/告警广播，支持多种分区键策略 | 调度事件接入 Kafka 数仓、流计算或统一审计总线 |
| **`ateng-job-plugin-event-rabbitmq`** | 接缝四 | `amqp-client` 模板化 Routing Key 与 Publisher Confirms 只读旁路事件广播 | 既有 RabbitMQ 基础设施的事件驱动协同 |
| **`ateng-job-plugin-event-rocketmq`** | 接缝四 | `rocketmq-client-java` 5.x Shaded（Apache-2.0，零黑名单泄漏）；**仅适用 RocketMQ 5.x Proxy** | 既有 Apache RocketMQ 5.x Proxy 生态的事件广播 |
| **`ateng-job-plugin-expr-cel`** | 条件引擎 | Apache-2.0 `dev.cel:cel`（Enforcer 定点隔离，绝不污染核心层/默认 Starter），强制 AST/迭代/步数上限 | 工作流 `CONDITION` 节点需要复杂算术、集合推导或正则组合路由 |

> **未发布至 Maven Central 的仓库模块**：可执行独立服务端 **`ateng-job-server`**（通过 GitHub Releases Fat Jar、GHCR/阿里云 ACR 镜像与 Helm Chart 分发）、`samples/*` 示例工程以及 `benchmarks/` 压测套件均跳过 Maven Central 发布，且已通过 CI 门禁 `scripts/verify-release-manifest.sh` 确保永不混入 `ateng-job-bom`。

### 3. Spring Boot 3.5 嵌入式引入（Maven / Gradle）

::: code-group

```xml [Maven (pom.xml)]
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.atengk</groupId>
      <artifactId>ateng-job-bom</artifactId>
      <version>1.1.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    implementation(platform("io.github.atengk:ateng-job-bom:1.1.0"))
    implementation("io.github.atengk:ateng-job-spring-boot-starter")
}
```

```groovy [Gradle Groovy (build.gradle)]
dependencies {
    implementation platform('io.github.atengk:ateng-job-bom:1.1.0')
    implementation 'io.github.atengk:ateng-job-spring-boot-starter'
}
```

:::

### 4. 纯 Java 17 零 Spring 内核引入（Maven / Gradle）

::: code-group

```xml [Maven (pom.xml)]
<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-engine</artifactId>
    <version>1.1.0</version>
  </dependency>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-storage-jdbc</artifactId>
    <version>1.1.0</version>
  </dependency>
</dependencies>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    implementation(platform("io.github.atengk:ateng-job-bom:1.1.0"))
    implementation("io.github.atengk:ateng-job-engine")
    implementation("io.github.atengk:ateng-job-storage-jdbc")
}
```

```groovy [Gradle Groovy (build.gradle)]
dependencies {
    implementation platform('io.github.atengk:ateng-job-bom:1.1.0')
    implementation 'io.github.atengk:ateng-job-engine'
    implementation 'io.github.atengk:ateng-job-storage-jdbc'
}
```

:::

### 5. 自定义数据库方言 SPI 插件开发依赖

为达梦 / 人大金仓之外的第 9+ 种专有数据库开发独立 `SqlDialectProvider` 扩展 JAR（通过 `-Dloader.path=./drivers` 外挂）时，只需以编译期依赖引入 `ateng-job-storage-jdbc`，避免重复打入内核类：

::: code-group

```xml [Maven (pom.xml)]
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-storage-jdbc</artifactId>
  <version>1.1.0</version>
  <scope>provided</scope>
</dependency>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    compileOnly("io.github.atengk:ateng-job-storage-jdbc:1.1.0")
}
```

:::

---

## 三、前端免登嵌入 SDK（npm `@atengk/job-embed`）

`@atengk/job-embed` 是零运行时依赖（`dependencies: {}`）、Apache-2.0 协议的独立公开 npm 包，与单 Jar 控制台内置的 `/ateng-job/embed-sdk.js` 共享同一份 TypeScript 源码真源。

### 1. 多包管理器安装

::: code-group

```bash [pnpm（推荐）]
# 安装正式稳定版（latest）
pnpm add @atengk/job-embed

# 抢先体验预发版（next）
pnpm add @atengk/job-embed@next
```

```bash [npm]
# 安装正式稳定版（latest）
npm install @atengk/job-embed

# 抢先体验预发版（next）
npm install @atengk/job-embed@next
```

```bash [yarn]
# 安装正式稳定版（latest）
yarn add @atengk/job-embed

# 抢先体验预发版（next）
yarn add @atengk/job-embed@next
```

:::

### 2. 包导出入口与产物结构

| 导入入口 / 文件 | 格式 | 适用场景 |
| :--- | :---: | :--- |
| `import { mount } from '@atengk/job-embed'` | ESM (`dist/index.mjs`) + 类型 (`dist/index.d.ts`) | Vite / Rollup / Webpack 5 / React / Vue / TypeScript 工程 |
| `const { mount } = require('@atengk/job-embed')` | CommonJS (`dist/index.cjs`) | 存量 CJS 构建工具链 |
| `import '@atengk/job-embed/iife'` | IIFE (`dist/embed-sdk.js`，挂载 `window.AtengJobEmbed`) | 静态资源拷贝托管或无模块化宿主脚本 |
| `<script src="/ateng-job/embed-sdk.js"></script>` | 后端单 Jar 内置 IIFE | 零前端安装依赖，与后端版本天然同步 |

验证已发布元数据与版本标签：

```bash
npm view @atengk/job-embed dist-tags versions license --registry=https://registry.npmjs.org
```

预期输出示例：

```text
dist-tags: { next: '0.3.0-rc.1', latest: '1.1.0' }
versions: [ '0.1.0', '0.2.0', '0.3.0', '1.0.0', '1.1.0' ]
license: 'Apache-2.0'
```

完整 16 项挂载参数、7 项句柄方法及 React / Vue / 原生 HTML 代码见 [免登 `iframe` 与 `@atengk/job-embed` SDK](../guide/embed-sdk.md)。

---

## 四、独立服务端可执行 Fat Jar（GitHub Releases）

每次发版均在 [GitHub Releases](https://github.com/atengk/ateng-job/releases) 挂载已完成 `-Pbuild-ui` 前端联编的 `ateng-job-server-<version>.jar` 与配套 `checksums.txt`。

### 直接下载与三端 SHA-256 完整性校验

::: code-group

```bash [Linux (bash)]
VERSION="1.1.0"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/ateng-job-server-${VERSION}.jar"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/checksums.txt"
sha256sum -c checksums.txt
```

```bash [macOS (zsh / bash)]
VERSION="1.1.0"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/ateng-job-server-${VERSION}.jar"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/checksums.txt"
shasum -a 256 -c checksums.txt
```

```powershell [Windows (PowerShell)]
$Version = "1.1.0"
Invoke-WebRequest "https://github.com/atengk/ateng-job/releases/download/v$Version/ateng-job-server-$Version.jar" -OutFile "ateng-job-server-$Version.jar"
Invoke-WebRequest "https://github.com/atengk/ateng-job/releases/download/v$Version/checksums.txt" -OutFile "checksums.txt"
$expected = (Get-Content .\checksums.txt | Select-Object -First 1).Split()[0].ToLower()
$actual = (Get-FileHash ".\ateng-job-server-$Version.jar" -Algorithm SHA256).Hash.ToLower()
if ($actual -ne $expected) { throw "SHA-256 校验失败: actual=$actual expected=$expected" }
Write-Host "ateng-job-server-$Version.jar: OK ($actual)"
```

:::

预期校验通过输出：

```text
ateng-job-server-1.1.0.jar: OK
```

详细启动命令、相对路径 `-Dloader.path=./drivers,./plugins` 外挂驱动/插件与五态轻鉴权（含 `ACCESS_TOKEN` 托管令牌、复合模式与 `SERVER_AUTH_V001`）见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)。

---

## 五、多架构容器镜像（GHCR + 阿里云 ACR）

官方镜像默认基于 `eclipse-temurin:21-jre-alpine`，以非 root 用户 `10001:10001` 运行于 `/app`，默认启用相对路径 `LOADER_PATH=./drivers,./plugins` 外置扩展目录，同时发布 **`linux/amd64`** 与 **`linux/arm64`** 双架构清单（GHCR 与阿里云 ACR 均为公开拉取，无需登录）：

```bash
# GitHub Container Registry（海外与 CI 环境推荐）
docker pull ghcr.io/atengk/ateng-job-server:1.1.0

# 阿里云容器镜像服务 ACR（国内网络加速推荐）
docker pull registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:1.1.0

# 核验多架构清单（确认同时包含 linux/amd64 与 linux/arm64）
docker buildx imagetools inspect ghcr.io/atengk/ateng-job-server:1.1.0
```

- **Tag 规则**：正式稳定版（如 `v1.1.0`）同步推送 `:1.1.0`、`:1.1`、`:1` 与 `:latest`；预发版（如 `v1.2.0-rc.1`）仅推送 `:1.2.0-rc.1`，绝不覆写任何浮动稳定标签。
- **单容器快速启动与 Compose 集群编排**：详见 [Docker 与 Compose 集群](../deploy/docker-compose.md)。

---

## 六、Kubernetes Helm OCI Chart（在线安装与内网离线导入）

官方 Helm Chart 托管于 GHCR OCI 仓库（`oci://ghcr.io/atengk/charts/ateng-job-server`），无需 `helm repo add`，直接使用 Helm 3.8+ 即可预览默认值、安装、滚动升级或拉取离线 `.tgz` 包导入政企/内网集群：

```bash
# 1. 预览完整默认 values.yaml
helm show values oci://ghcr.io/atengk/charts/ateng-job-server --version 1.1.0 > values.yaml

# 2. 幂等安装或滚动升级（Helm 推荐用法）
helm upgrade --install ateng-job-server oci://ghcr.io/atengk/charts/ateng-job-server \
  --version 1.1.0 \
  --namespace ateng-job --create-namespace \
  -f values.yaml

# 3. 离线环境：在外网机拉取 Chart 压缩包并拷贝至内网集群安装
helm pull oci://ghcr.io/atengk/charts/ateng-job-server --version 1.1.0
# 内网执行：
helm upgrade --install ateng-job-server ./ateng-job-server-1.1.0.tgz \
  --namespace ateng-job --create-namespace \
  -f values-offline.yaml
```

完整的 `values.yaml` 参数表、外置 JDBC 驱动注入方案（衍生镜像 / 原生 YAML）、NGINX Ingress SSE 防缓冲与 `ServiceMonitor` 见 [Kubernetes（Helm 与 YAML）](../deploy/kubernetes.md)。

---

## 下一步

- 查阅 `1.x` 白名单兼容边界、JDK/Spring Boot 矩阵与安全维护窗口 → [版本兼容性与支持策略](./compatibility-and-support.md)
- 直接复制 7 套典型业务场景的完整配置模板 → [全量配置参考与场景模板](./configuration.md)
- 按业务场景选择嵌入式 P2P 或独立服务端拓扑 → [典型业务场景与选型矩阵](../guide/scenarios.md)
- 了解 30 秒本地体验与第一个 `@AtengJob` 任务 → [5 分钟快速上手](../guide/quickstart.md)
