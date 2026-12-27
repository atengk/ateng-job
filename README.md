# ateng-job

<p align="center">
  <strong>嵌入式极简起步、插件化云原生升维的 Apache-2.0 全开源现代任务调度平台</strong>
</p>

<p align="center">
  <a href="https://github.com/atengk/ateng-job/actions/workflows/ci.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/atengk/ateng-job/ci.yml?branch=main&label=CI&style=flat-square" alt="CI Status" />
  </a>
  <a href="https://github.com/atengk/ateng-job/releases">
    <img src="https://img.shields.io/github/v/release/atengk/ateng-job?style=flat-square" alt="Release" />
  </a>
  <a href="https://github.com/atengk/ateng-job/milestones">
    <img src="https://img.shields.io/badge/Roadmap-M1%20%7C%20M2%20%7C%20M3-blueviolet?style=flat-square" alt="Roadmap" />
  </a>
  <a href="./LICENSE">
    <img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg?style=flat-square" alt="License" />
  </a>
  <a href="./CONTRIBUTING.md">
    <img src="https://img.shields.io/badge/PRs-welcome-brightgreen.svg?style=flat-square" alt="PRs Welcome" />
  </a>
</p>

---

## 📖 项目简介

`ateng-job` 致力于填补 Java 生态中“无 UI 轻量嵌入库”与“重型独立调度中心或商业阉割平台”之间的断层——**小可零额外进程细胞级嵌入三方业务系统，大可通过一等开源插件无缝升维为云原生分布式调度中心**：

- **零重中间件极简起步（M1）**：仅需单个关系数据库（PostgreSQL / MySQL 8+ / MariaDB 走原生 `FOR UPDATE SKIP LOCKED` 快路径，达梦 DM8 / 人大金仓 / Oracle 走 ANSI SQL + 乐观锁降级）即可在宿主进程内组成去中心化多活集群，支持同事务一次性延迟入队、DTO 自动推导参数表单、实时 SSE 日志与原生轻量多租户；
- **纯 Java/JDBC 零污染内核**：核心层仅依赖 JDK 17 标准库 + `slf4j-api`，全链路采用 `ReentrantLock` 与 `Semaphore` 背压原生兼容 JDK 21 / JDK 25 虚拟线程；框架适配层首发 Spring Boot 3.5 WebMVC 薄 Starter 并预留 Spring Boot 4 适配位；
- **现代控制台无感嵌入**：基于 React 19 + TypeScript + Tailwind CSS v4 + `shadcn/ui` 构建，一套产物同时交付**单 Jar 内置静态 SPA** 与**免登通信 `iframe` 桥接 SDK**，跨框架零依赖冲突融入任意三方管理后台；
- **四大接缝渐进升维（M2 / M3）**：围绕执行传输、无状态触发唤醒、云原生日志存储与只读旁路事件四大一等接缝，按需插拔跨库 HTTP Pull 独立中心（`ateng-job-server` Jar / Docker / Helm）、`Lettuce` Redis 无状态唤醒、零 SDK `Loki 3.0+` / `S3` 日志插件，以及集中式状态机驱动的动态切片与轻量 JSON DAG（`@xyflow/react`）编排——**全能力 Apache-2.0 开源，零商业 Pro 墙**。

> 📌 **当前阶段**：顶层架构评估、竞品/技术栈一手调研、8 篇核心 ADR、M1 详细技术规格书（[#16](https://github.com/atengk/ateng-job/issues/16)）与 15 张垂直切片研发工单均已定型就绪，正式进入 **M1 工程脚手架与 TDD 迭代研发阶段**。
>
> 🗺️ **查看完整演进规划（M1 / M2 / M3）**：请直接查阅 [**项目架构演进路线图 (docs/ROADMAP.md)**](./docs/ROADMAP.md) 或前往 [**GitHub Milestones**](https://github.com/atengk/ateng-job/milestones)。

---

## 📚 架构文档导航

| 文档入口 | 说明 |
| :--- | :--- |
| [**docs/ROADMAP.md**](./docs/ROADMAP.md) | **M1 / M2 / M3 演进路线总览**、四大插件接缝、零返工演进不变量与交付标准 |
| [**CONTEXT.md**](./CONTEXT.md) | 项目统一领域术语表（13 项核心领域概念及规避词规范） |
| [**docs/adr/**](./docs/adr/) | 架构决策记录（`ADR-0001` ~ `ADR-0008`），记录所有不可逆架构拍板与取舍依据 |
| [**docs/research/**](./docs/research/) | 4 份一手技术调研报告（主流调度框架横评、前端嵌入方案、后端框架与中间件评估、Vue 3 vs React 19 对决） |
| [**docs/agents/**](./docs/agents/) | AI Agent 工单追踪、分诊标签与领域文档消费规范 |

---

## 🛠️ 本地协作与开发规范

### 1. 克隆仓库并激活提交守门钩子

```bash
git clone https://github.com/atengk/ateng-job.git
cd ateng-job

# 激活本地 Conventional Commits 守门钩子
git config core.hooksPath .githooks
```

### 2. 分支协作流程（GitHub Flow）

本项目采用纯正 **GitHub Flow**（单主干 `main` + 短命特性分支）：
1. 从最新 `main` 切出短命分支（如 `feat/m1-core-ddl`、`fix/...`、`docs/...`）；
2. 使用精准路径暂存（`git add <file-path>`），并通过原生 `git commit` 或 [scripts/commit.sh](./scripts/commit.sh) 提交符合 Conventional Commits 规范的改动：
   ```bash
   git add <file-path>
   bash scripts/commit.sh -t feat -s core -m "清晰描述本次改动" -y
   ```
3. 推送分支并向 `main` 发起 Pull Request，等待 CI 全部门禁绿灯后采用 **Squash and merge** 合入（合并后自动删除源分支）。

### 3. 版本发版

本项目支持 GitHub 网页端一键发版、原生 Git 标签发版及本地防呆脚本 [scripts/release.sh](./scripts/release.sh) 三种发版路径，详见 [贡献指南 - 版本发版机制](./CONTRIBUTING.md#4-版本发版机制与发布说明)。历史版本记录可在 [GitHub Releases](https://github.com/atengk/ateng-job/releases) 查看。

---

## 📂 当前仓库目录结构

```text
.
├── .github/
│   ├── ISSUE_TEMPLATE/             # Bug / 特性反馈模板与治理配置
│   ├── workflows/
│   │   ├── ci.yml                  # 持续集成与质量门禁流水线
│   │   └── release.yml             # 自动化发版与更新日志生成流水线
│   ├── CODEOWNERS                  # 代码属主与 PR 审阅者配置
│   ├── dependabot.yml              # 依赖自动更新巡检配置
│   └── PULL_REQUEST_TEMPLATE.md    # Pull Request 提交模板
├── .githooks/
│   └── commit-msg                  # Git 原生提交规范守护钩子
├── docs/
│   ├── ROADMAP.md                  # M1 / M2 / M3 架构演进路线图总览
│   ├── adr/                        # 架构决策记录 (ADR-0001 ~ ADR-0008)
│   ├── agents/                     # AI Agent 协作规范配置
│   └── research/                   # 4 份一手技术与架构调研档案
├── scripts/
│   ├── commit.sh                   # Conventional Commits 规范化提交助手
│   └── release.sh                  # 版本发版前置自检与防呆脚本
├── .cliff.toml                     # git-cliff 变更日志提取配置
├── .dockerignore                   # Docker 构建上下文忽略配置
├── .editorconfig                   # 跨编辑器编码与缩进规范
├── .gitattributes                  # 跨平台换行符归一化配置 (LF)
├── .gitignore                      # 通用忽略配置
├── AGENTS.md                       # AI Agent 协作规范入口
├── CODE_OF_CONDUCT.md              # 社区行为准则
├── CONTEXT.md                      # 项目领域术语表
├── CONTRIBUTING.md                 # 贡献指南与提交规范
├── LICENSE                         # 开源许可证 (Apache-2.0)
├── README.md                       # 项目主文档
└── SECURITY.md                     # 安全策略与漏洞披露指南
```

---

## 🤝 参与贡献

欢迎任何形式的贡献与建议！提交代码前请先阅读 [贡献指南 (CONTRIBUTING.md)](./CONTRIBUTING.md) 与 [路线图 (docs/ROADMAP.md)](./docs/ROADMAP.md)。

---

## 📄 开源许可证

本项目基于 [Apache License 2.0](./LICENSE) 协议开源。
