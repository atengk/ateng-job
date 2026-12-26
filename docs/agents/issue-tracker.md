# 工单追踪器：GitHub (Issue tracker: GitHub)

本仓库的工单（Issue）与需求规格（Spec）统一托管在 GitHub Issues（目标仓库：`atengk/ateng-job`），所有读写操作均通过 `gh` CLI 执行。

## 操作约定 (Conventions)

- **创建工单**：`gh issue create --title "..." --body "..."`；多行正文请使用 heredoc 或 `--body-file`。
- **读取工单**：`gh issue view <number> --json number,title,body,labels,comments`。
- **列出工单**：`gh issue list --state open --json number,title,body,labels,comments --jq '[.[] | {number, title, body, labels: [.labels[].name], comments: [.comments[].body]}]'`，按需配合 `--label` 与 `--state` 过滤。
- **建立父子工单（Sub-issue）**：使用 `gh issue create --parent <parent> ...`，或在创建后执行 `gh issue edit <parent> --add-sub-issue <child>`（需 `gh` 2.94+）。旧版本 `gh` 可调用 `gh api --method POST repos/<owner>/<repo>/issues/<parent>/sub_issues -F sub_issue_id=<child-db-id>`（使用数据库数字 ID，见下方 **阻塞依赖**）。若仓库未启用 sub-issues，则在子工单正文顶部标注 `Part of #<parent>`。
- **阻塞依赖（Blocking）**：优先使用 GitHub 原生 issue dependencies 作为规范且界面可见的依赖关系。使用 `gh issue create --blocked-by <n>,<n> ...` 或 `gh issue edit <child> --add-blocked-by <blocker>`（需 `gh` 2.94+）添加依赖。旧版本 `gh` 可调用 `gh api --method POST repos/<owner>/<repo>/issues/<child>/dependencies/blocked_by -F issue_id=<blocker-db-id>`，其中 `<blocker-db-id>` 为阻塞方的数字**数据库 ID**（通过 `gh api repos/<owner>/<repo>/issues/<n> --jq .id` 获取，注意不是 `#number` 或 `node_id`）。若原生依赖不可用，回退为在子工单正文顶部写入 `Blocked by: #<n>, #<n>`。当所有阻塞工单均关闭时，该工单即解除阻塞。
- **统计未关闭的阻塞项**：`gh api repos/<owner>/<repo>/issues/<n> --jq .issue_dependencies_summary.blocked_by`（仅统计未关闭阻塞项，返回 `0` 表示可启动）。注意 `gh issue view <n> --json blockedBy` 会同时列出已关闭阻塞项，需过滤：`--jq '[.blockedBy.nodes[] | select(.state == "OPEN")] | length'`。
- **发表评论**：`gh issue comment <number> --body "..."`。
- **增删标签**：`gh issue edit <number> --add-label "..."` / `--remove-label "..."`。
- **关闭工单**：先通过 `gh issue comment <number> --body "..."` 写明关闭说明，再执行 `gh issue close <number>`（对已关闭工单执行 `gh issue close --comment` 会静默丢弃评论并返回 0）。

在本地仓库内执行时，`gh` 会自动从 `git remote -v` 推断目标仓库。

仅向用户自己的仓库提交工单，切勿误提交至 `mattpocock/skills`（技能源仓库）。在 Fork 仓库中 `gh` 可能默认指向上游父仓库，因此在每次会话首次执行 `gh issue create` 前，请先运行 `gh repo view --json nameWithOwner` 校验目标仓库；若非本仓库请向用户确认。

## 将 Pull Request 作为分诊入口 (Pull requests as a triage surface)

**PRs as a request surface: no.** _（若本仓库希望将外部 PR 视作需求提案纳入 `/triage` 分诊队列，请将此处改为 `yes`。）_

当设置为 `yes` 时，PR 沿用与 Issue 相同的标签和状态流转，改用 `gh pr` 对应命令：

- **读取 PR**：依次执行 `gh pr view <number>`、`gh pr view <number> --comments`（非 TTY 下 `--comments` 仅输出评论、不含正文）以及 `gh pr diff <number>` 查看代码变更。
- **列出待分诊外部 PR**：`gh api --paginate 'repos/{owner}/{repo}/pulls?state=open' --jq '.[] | select(.author_association | IN("OWNER","MEMBER","COLLABORATOR") | not) | {number, title, author: .user.login, author_association, labels: [.labels[].name]}'`。
- **评论 / 标签 / 关闭**：使用 `gh pr comment`、`gh pr edit --add-label`/`--remove-label`、`gh pr close`。

GitHub 中 Issue 与 PR 共享同一编号空间，单独的 `#42` 可能是其中任意一种：先尝试 `gh pr view 42`，失败再回退 `gh issue view 42`。

## 当技能要求“发布到工单追踪器 (publish to the issue tracker)”时

创建一个 GitHub Issue。

## 当技能要求“获取对应工单 (fetch the relevant ticket)”时

按上方 **读取工单** 约定执行读取。

## 寻路协作操作 (Wayfinding operations)

供 `/wayfinder` 技能使用。**地图（map）** 是单个父 Issue，各个任务节点为关联的 **子工单（child）**。

- **地图（Map）**：单个带 `wayfinder:map` 标签的 Issue，正文承载 Notes / Decisions-so-far / Fog。创建命令：`gh issue create --label wayfinder:map`。
- **子工单（Child ticket）**：作为 GitHub sub-issue 关联至地图（见 **建立父子工单**）；若未启用 sub-issues，则将其加入地图正文的任务列表，并在子工单正文顶部标注 `Part of #<map>`。按类型打标 `wayfinder:<type>`（`research` / `prototype` / `grilling` / `task`）；认领后指派给负责推进的开发者。
- **阻塞依赖（Blocking）**：同上方 **操作约定** 中的阻塞依赖规则。
- **前沿队列查询（Frontier query）**：列出地图下处于 `open` 状态的子工单（`gh issue list --state open`，限定在地图的 sub-issues 或任务列表内），过滤掉存在未关闭阻塞项（见 **统计未关闭的阻塞项** 或 `Blocked by` 行中的未关闭项）或已有 assignee 的工单；按地图顺序取第一项。
- **认领（Claim）**：`gh issue edit <n> --add-assignee @me`，作为会话中的首次写操作。
- **解决（Resolve）**：先 `gh issue comment <n> --body "<answer>"`，再 `gh issue close <n>`，随后向地图正文的 Decisions-so-far 追加上下文指针（核心结论 + 链接）。
