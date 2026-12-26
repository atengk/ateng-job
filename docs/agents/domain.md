# 领域文档消费规范 (Domain Docs)

本仓库采用 **单上下文（`single-context`）** 布局。以下规范说明工程技能在探索代码库时如何读取与遵循领域文档。

## 探索代码前先读这些文档

- 仓库根目录的 **`CONTEXT.md`**，或
- 仓库根目录的 **`CONTEXT-MAP.md`**（若存在，指向各业务上下文的 `CONTEXT.md`，按需阅读与当前主题相关的上下文文档）。
- **`docs/adr/`**：阅读涉及当前工作区域的架构决策记录（ADR）。若后续演进为多上下文仓库，同步查阅 `src/<context>/docs/adr/` 下的上下文级决策。

若上述文件尚未存在，**静默跳过并继续推进**——不要对缺失报警，也不要提前建议预先创建空文件。`/domain-modeling` 技能（通常经由 `/grill-with-docs` 或 `/improve-codebase-architecture` 触发）会在领域术语或关键决策真正落定时按需惰性创建它们。

## 目录结构

单上下文仓库（本仓库当前采用）：

```text
/
├── CONTEXT.md
├── docs/adr/
│   ├── 0001-example-decision.md
│   └── 0002-another-decision.md
└── src/
```

多上下文仓库（仅在根目录存在 `CONTEXT-MAP.md` 时启用）：

```text
/
├── CONTEXT-MAP.md
├── docs/adr/                          ← 系统级架构决策
└── src/
    ├── <context-a>/
    │   ├── CONTEXT.md
    │   └── docs/adr/                  ← 上下文级架构决策
    └── <context-b>/
        ├── CONTEXT.md
        └── docs/adr/
```

## 遵循术语表词表

当输出中提及领域概念（如工单标题、重构方案、缺陷假设、测试用例命名）时，统一使用 `CONTEXT.md` 中定义的标准术语，不要漂移到术语表已明确规避的同义词。

若当前需要的核心概念尚未收录在术语表中，这说明要么正在引入项目未约定的新表述（请重新审视），要么存在真实的领域词表缺口（记录下来交由 `/domain-modeling` 补齐）。

## 显式标出 ADR 冲突

如果拟议方案与既有 ADR 相冲突，请明确指出而非静默覆盖：

> _与 ADR-0001 存在冲突，但值得重新讨论，原因是……_
