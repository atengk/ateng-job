# ateng-job

<p align="center">
  <strong>ateng-job 项目仓库（项目初始化阶段，待补充具体业务定位与功能介绍）</strong>
</p>

<p align="center">
  <a href="https://github.com/atengk/ateng-job/actions/workflows/ci.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/atengk/ateng-job/ci.yml?branch=main&label=CI&style=flat-square" alt="CI Status" />
  </a>
  <a href="https://github.com/atengk/ateng-job/releases">
    <img src="https://img.shields.io/github/v/release/atengk/ateng-job?style=flat-square" alt="Release" />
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

`ateng-job` 目前已完成基础工程底座初始化，后续将持续补充核心业务定位、架构设计与使用文档。

当前仓库已内置以下基础设施：
- **持续集成与自动化发版**：基于 GitHub Actions 的 [CI 门禁](./.github/workflows/ci.yml) 与 [GitHub Release 发版流水线](./.github/workflows/release.yml)（配合 [.cliff.toml](./.cliff.toml) 自动生成更新日志）；
- **提交规范与本地守门**：内置原生 Git 钩子 [.githooks/commit-msg](./.githooks/commit-msg) 及工程辅助脚本 [scripts/commit.sh](./scripts/commit.sh)、[scripts/release.sh](./scripts/release.sh)；
- **AI Agent 协作配置**：根目录 [AGENTS.md](./AGENTS.md) 与 [docs/agents/](./docs/agents/) 已接入 GitHub Issues 工单追踪、分诊标签词表与领域文档消费规范；
- **社区治理与安全规范**：包含 [贡献指南](./CONTRIBUTING.md)、[行为准则](./CODE_OF_CONDUCT.md)、[安全策略](./SECURITY.md) 与 Issue / PR 规范模板。

---

## 🛠️ 快速开始

### 1. 环境准备

克隆仓库并进入工作目录：

```bash
git clone https://github.com/atengk/ateng-job.git
cd ateng-job
```

### 2. 激活本地提交规范钩子

```bash
# 激活本地 Conventional Commits 守门钩子
git config core.hooksPath .githooks
```

### 3. 本地构建与测试

> 当前处于通用项目初始化阶段，确定技术栈并引入业务代码后，请在此补充依赖安装、本地启动与测试命令，并同步更新 [.github/workflows/ci.yml](./.github/workflows/ci.yml)。

### 4. 日常规范提交

可直接通过原生 `git commit` 提交（需符合 Conventional Commits 规范），或使用内置提交助手 [scripts/commit.sh](./scripts/commit.sh)：

```bash
# 交互式引导提交
bash scripts/commit.sh

# 非交互式提交（先精准 git add 目标文件）
git add <file-path>
bash scripts/commit.sh -t feat -s core -m "清晰描述本次改动" -y
```

---

## 🚀 版本发版

本项目支持以下三种发版方式，详细说明请参阅 [贡献指南 - 版本发版机制](./CONTRIBUTING.md#4-版本发版机制与发布说明)：

1. **GitHub 网页端一键发版**：前往仓库 **Actions -> GitHub Release -> Run workflow**，输入版本号（如 `v1.0.0`）触发；
2. **原生 Git 标签发版**：在最新 `main` 分支执行 `git tag -a v1.0.0 -m "Release v1.0.0" && git push origin v1.0.0`；
3. **本地防呆脚本发版**：运行 `bash scripts/release.sh --dry-run` 预检，确认无误后执行 `bash scripts/release.sh`。

所有历史版本的更新日志与发布说明均可在 [GitHub Releases](https://github.com/atengk/ateng-job/releases) 查看。

---

## 📂 仓库目录结构

```text
.
├── .github/
│   ├── ISSUE_TEMPLATE/
│   │   ├── bug_report.md           # Bug 缺陷反馈模板
│   │   ├── feature_request.md      # 新特性建议模板
│   │   └── config.yml              # Issue 治理配置
│   ├── workflows/
│   │   ├── ci.yml                  # 持续集成与质量门禁流水线
│   │   └── release.yml             # 自动化发版与更新日志生成流水线
│   ├── CODEOWNERS                  # 代码属主与 PR 审阅者配置
│   ├── dependabot.yml              # 依赖自动更新巡检配置
│   └── PULL_REQUEST_TEMPLATE.md    # Pull Request 提交模板
├── .githooks/
│   └── commit-msg                  # Git 原生提交规范守护钩子
├── docs/
│   └── agents/                     # AI Agent 工单追踪、分诊标签与领域文档规范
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
├── CONTRIBUTING.md                 # 贡献指南与提交规范
├── LICENSE                         # 开源许可证 (Apache-2.0)
├── README.md                       # 项目主文档
└── SECURITY.md                     # 安全策略与漏洞披露指南
```

---

## 🤝 参与贡献

欢迎任何形式的贡献与建议！提交代码前请先阅读 [贡献指南 (CONTRIBUTING.md)](./CONTRIBUTING.md)。

---

## 📄 开源许可证

本项目基于 [Apache License 2.0](./LICENSE) 协议开源。
