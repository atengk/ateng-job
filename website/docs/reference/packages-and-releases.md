# 下载、安装与官方制品仓库

> **场景痛点**：AtengJob 同时面向 Spring Boot 业务后端、纯 Java 批处理、现代前端门户与云原生运维团队，对外分发 Maven Central 8 个 Java 模块、npm 前端嵌入 SDK、可执行 Fat Jar、多架构容器镜像以及 Helm OCI Chart 共 5 类官方制品。本页集中给出全部坐标、官方仓库地址、正式版与预发版切换方法以及完整性校验命令。

## 一、5 大官方制品仓库全景总览

每次打标发版均由 [`.github/workflows/release.yml`](https://github.com/atengk/ateng-job/blob/main/.github/workflows/release.yml) 通过自动化门禁后统一产出并同步至以下 5 个官方分发通道（所有渠道版本号严格对齐）：

| 制品类别 | 坐标 / 镜像名 | 官方仓库地址 | 适用角色与场景 |
| :--- | :--- | :--- | :--- |
| **Java 后端包（8 模块）** | `io.github.atengk:ateng-job-*` | [Maven Central (`io.github.atengk`)](https://central.sonatype.com/namespace/io.github.atengk) | Spring Boot 3.5 嵌入式业务、纯 Java 17 内核嵌入、自定义 SPI 插件开发 |
| **前端免登嵌入 SDK** | `@atengk/job-embed` | [npm (`@atengk/job-embed`)](https://www.npmjs.com/package/@atengk/job-embed) | Vue 3 / React / Angular / TypeScript 宿主门户免登嵌入调度控制台 |
| **独立服务端 Fat Jar** | `ateng-job-server-<version>.jar` + `checksums.txt` | [GitHub Releases](https://github.com/atengk/ateng-job/releases) | 物理机 / 虚拟机一条命令拉起独立调度与控制台服务（支持 `-Dloader.path` 外挂驱动） |
| **多架构容器镜像** | `ghcr.io/atengk/ateng-job-server:<version>`<br>`registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:<version>` | [GHCR Packages](https://github.com/atengk/ateng-job/pkgs/container/ateng-job-server) / 阿里云 ACR（国内加速） | `linux/amd64` + `linux/arm64` 双架构 Docker、Compose 与 Kubernetes 部署 |
| **Kubernetes Helm Chart** | `oci://ghcr.io/atengk/charts/ateng-job-server` | [GHCR Helm OCI](https://github.com/atengk/ateng-job/pkgs/container/charts%2Fateng-job-server) | Kubernetes 生产多副本编排、PDB、探针、Ingress SSE 与 Prometheus `ServiceMonitor` |

### 正式稳定版（`0.1.0`）与预发版通道对照

本文档站正文命令默认以 M1 首个正式稳定版 **`0.1.0`** 演示；如需提前尝鲜后续迭代的预发版（`-rc.x` / `next` 通道），按如下规则替换版本号即可：

| 分发渠道 | 正式稳定版（`v0.1.0`） | 预发版通道（如 `v0.1.0-rc.2`） |
| :--- | :--- | :--- |
| **Maven Central** | `<version>0.1.0</version>` | `<version>0.1.0-rc.2</version>` |
| **npm (`@atengk/job-embed`)** | `pnpm add @atengk/job-embed`（`latest` 标签） | `pnpm add @atengk/job-embed@next`（或 `@0.1.0-rc.2`） |
| **GitHub Releases** | [Latest Release (`v0.1.0`)](https://github.com/atengk/ateng-job/releases/latest) | [Releases Pre-release](https://github.com/atengk/ateng-job/releases) |
| **Docker 镜像（GHCR / ACR）** | 推送 `:0.1.0` 与 `:latest` | 仅推送 `:0.1.0-rc.2`（不覆写 `:latest`） |
| **Helm OCI Chart** | `--version 0.1.0` | `--version 0.1.0-rc.2` |

---

## 二、后端 Java 包（Maven Central 全 8 模块）

### 1. 已发布 8 模块坐标与选型矩阵

AtengJob 遵循三层物理依赖隔离，仅将可复用的库与 BOM 发布至 Maven Central：

| ArtifactId | 打包类型 | 定位与传递依赖 | 何时需要显式引入 |
| :--- | :---: | :--- | :--- |
| **`ateng-job-bom`** | `pom` | 统一锁定全部 6 个业务 JAR 版本（零版本漂移） | **所有 Maven / Gradle 工程强烈推荐首先导入** |
| **`ateng-job-spring-boot-starter`** | `jar` | Spring Boot 3.5 自动装配入口，传递聚合 `core`/`storage-jdbc`/`engine`/`admin-api`/`ui` | **绝大多数 Spring Boot 业务服务只需引入此模块** |
| **`ateng-job-engine`** | `jar` | 纯 Java 17 调度与执行引擎（仅 JDK 17 + `slf4j-api`） | 非 Spring / 纯 Java 17 嵌入式工程 |
| **`ateng-job-storage-jdbc`** | `jar` | 零 ORM 纯 JDBC 存储、6 表幂等迁移器、8 套内置方言与 `SqlDialectProvider` SPI | 纯 Java 工程搭配 `engine` 使用；或开发自定义方言 SPI 插件时声明为 `provided`/`compileOnly` |
| **`ateng-job-core`** | `jar` | 领域模型（`JobDefinition`/`JobExecution`）、6 位 Cron、UUIDv7、四大核心 SPI | 仅编写公共 API 契约、自定义 `ExecutionEventSink` / `JobLogStore` 或独立子模块引用 |
| **`ateng-job-admin-api`** | `jar` | WebMVC 控制面 REST/SSE 控制器、RFC 9457 异常映射、`AtengJobAuthProvider` / `TenantScopeResolver` SPI | 仅需自定义装配控制面或扩展鉴权 SPI 而脱离默认 Starter 时引入 |
| **`ateng-job-ui`** | `jar` | 单 Jar 静态控制台壳（`META-INF/resources/ateng-job/` 内嵌 SPA 与 `embed-sdk.js`）及 `AtengJobConsoleAssets` 探测类 | 已由 Starter 自动引入；纯接口微服务如需剔除内置前端资源可在 Starter 中 `<exclusion>` |
| **`ateng-job-parent`** | `pom` | 内部构建父 POM（依赖治理、Enforcer 与发版配置） | 由上述模块作为父 POM 引用，业务工程无需显式声明 |

> **未发布至 Maven Central 的仓库模块**：可执行独立服务端 **`ateng-job-server`**（通过 GitHub Releases Fat Jar、GHCR/阿里云 ACR 镜像与 Helm Chart 分发）及 `samples/*` 示例工程均跳过 Maven Central 发布，且已从 `ateng-job-bom` 剔除，避免下游拉取到不存在的坐标。

### 2. Spring Boot 3.5 嵌入式引入（Maven / Gradle）

::: code-group

```xml [Maven (pom.xml)]
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.atengk</groupId>
      <artifactId>ateng-job-bom</artifactId>
      <version>0.1.0</version>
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
    implementation(platform("io.github.atengk:ateng-job-bom:0.1.0"))
    implementation("io.github.atengk:ateng-job-spring-boot-starter")
}
```

```groovy [Gradle Groovy (build.gradle)]
dependencies {
    implementation platform('io.github.atengk:ateng-job-bom:0.1.0')
    implementation 'io.github.atengk:ateng-job-spring-boot-starter'
}
```

:::

### 3. 纯 Java 17 零 Spring 内核引入（Maven / Gradle）

::: code-group

```xml [Maven (pom.xml)]
<dependencies>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-engine</artifactId>
    <version>0.1.0</version>
  </dependency>
  <dependency>
    <groupId>io.github.atengk</groupId>
    <artifactId>ateng-job-storage-jdbc</artifactId>
    <version>0.1.0</version>
  </dependency>
</dependencies>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    implementation(platform("io.github.atengk:ateng-job-bom:0.1.0"))
    implementation("io.github.atengk:ateng-job-engine")
    implementation("io.github.atengk:ateng-job-storage-jdbc")
}
```

```groovy [Gradle Groovy (build.gradle)]
dependencies {
    implementation platform('io.github.atengk:ateng-job-bom:0.1.0')
    implementation 'io.github.atengk:ateng-job-engine'
    implementation 'io.github.atengk:ateng-job-storage-jdbc'
}
```

:::

### 4. 自定义数据库方言 SPI 插件开发依赖

为达梦 / 人大金仓之外的第 9+ 种专有数据库开发独立 `SqlDialectProvider` 扩展 JAR（通过 `-Dloader.path=./drivers` 外挂）时，只需以编译期依赖引入 `ateng-job-storage-jdbc`，避免重复打入内核类：

::: code-group

```xml [Maven (pom.xml)]
<dependency>
  <groupId>io.github.atengk</groupId>
  <artifactId>ateng-job-storage-jdbc</artifactId>
  <version>0.1.0</version>
  <scope>provided</scope>
</dependency>
```

```kotlin [Gradle Kotlin DSL (build.gradle.kts)]
dependencies {
    compileOnly("io.github.atengk:ateng-job-storage-jdbc:0.1.0")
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
dist-tags: { next: '0.1.0-rc.2', latest: '0.1.0' }
versions: [ '0.1.0-rc.1', '0.1.0-rc.2', '0.1.0' ]
license: 'Apache-2.0'
```

完整 16 项挂载参数、7 项句柄方法及 React / Vue / 原生 HTML 代码见 [免登 `iframe` 与 `@atengk/job-embed` SDK](../guide/embed-sdk.md)。

---

## 四、独立服务端可执行 Fat Jar（GitHub Releases）

每次发版均在 [GitHub Releases](https://github.com/atengk/ateng-job/releases) 挂载已完成 `-Pbuild-ui` 前端联编的 `ateng-job-server-<version>.jar` 与配套 `checksums.txt`。

### 直接下载与三端 SHA-256 完整性校验

::: code-group

```bash [Linux (bash)]
VERSION="0.1.0"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/ateng-job-server-${VERSION}.jar"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/checksums.txt"
sha256sum -c checksums.txt
```

```bash [macOS (zsh / bash)]
VERSION="0.1.0"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/ateng-job-server-${VERSION}.jar"
curl -fSLO "https://github.com/atengk/ateng-job/releases/download/v${VERSION}/checksums.txt"
shasum -a 256 -c checksums.txt
```

```powershell [Windows (PowerShell)]
$Version = "0.1.0"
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
ateng-job-server-0.1.0.jar: OK
```

详细启动命令、相对路径 `-Dloader.path=./drivers,./plugins` 外挂驱动/插件与三态无表鉴权见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)。

---

## 五、多架构容器镜像（GHCR + 阿里云 ACR）

官方镜像默认基于 `eclipse-temurin:21-jre-alpine`，以非 root 用户 `10001:10001` 运行于 `/app`，默认启用相对路径 `LOADER_PATH=./drivers,./plugins` 外置扩展目录，同时发布 **`linux/amd64`** 与 **`linux/arm64`** 双架构清单（GHCR 与阿里云 ACR 均为公开拉取，无需登录）：

```bash
# GitHub Container Registry（海外与 CI 环境推荐）
docker pull ghcr.io/atengk/ateng-job-server:0.1.0

# 阿里云容器镜像服务 ACR（国内网络加速推荐）
docker pull registry.cn-chengdu.aliyuncs.com/atengk/ateng-job-server:0.1.0

# 核验多架构清单（确认同时包含 linux/amd64 与 linux/arm64）
docker buildx imagetools inspect ghcr.io/atengk/ateng-job-server:0.1.0
```

- **Tag 规则**：正式稳定版（如 `v0.1.0`）同步推送 `:0.1.0` 与 `:latest`；预发版（如 `v0.1.0-rc.2`）仅推送 `:0.1.0-rc.2`，绝不污染 `:latest`。
- **单容器快速启动与 Compose 集群编排**：详见 [Docker 与 Compose 集群](../deploy/docker-compose.md)。

---

## 六、Kubernetes Helm OCI Chart（在线安装与内网离线导入）

官方 Helm Chart 托管于 GHCR OCI 仓库（`oci://ghcr.io/atengk/charts/ateng-job-server`），无需 `helm repo add`，直接使用 Helm 3.8+ 即可预览默认值、安装、滚动升级或拉取离线 `.tgz` 包导入政企/内网集群：

```bash
# 1. 预览完整默认 values.yaml
helm show values oci://ghcr.io/atengk/charts/ateng-job-server --version 0.1.0 > values.yaml

# 2. 幂等安装或滚动升级（Helm 推荐用法）
helm upgrade --install ateng-job-server oci://ghcr.io/atengk/charts/ateng-job-server \
  --version 0.1.0 \
  --namespace ateng-job --create-namespace \
  -f values.yaml

# 3. 离线环境：在外网机拉取 Chart 压缩包并拷贝至内网集群安装
helm pull oci://ghcr.io/atengk/charts/ateng-job-server --version 0.1.0
# 内网执行：
helm upgrade --install ateng-job-server ./ateng-job-server-0.1.0.tgz \
  --namespace ateng-job --create-namespace \
  -f values-offline.yaml
```

完整的 `values.yaml` 参数表、外置 JDBC 驱动注入方案（衍生镜像 / 原生 YAML）、NGINX Ingress SSE 防缓冲与 `ServiceMonitor` 见 [Kubernetes（Helm 与 YAML）](../deploy/kubernetes.md)。

---

## 下一步

- 直接复制 6 套典型业务场景的完整配置模板 → [全量配置参考与场景模板](./configuration.md)
- 按业务场景选择嵌入式 P2P 或独立服务端拓扑 → [典型业务场景与选型矩阵](../guide/scenarios.md)
- 了解 30 秒本地体验与第一个 `@AtengJob` 任务 → [5 分钟快速上手](../guide/quickstart.md)
