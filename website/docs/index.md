---
layout: home

hero:
  name: "AtengJob"
  text: "现代 Java 任务调度与轻量编排平台"
  tagline: "仅需关系数据库即可嵌入运行，自带可视化控制台与实时日志；原生支持动态切片与工作流 DAG，按需零重构升维为跨库云原生调度中心。"
  image:
    src: /logo.svg
    alt: AtengJob Logo
  actions:
    - theme: brand
      text: 5 分钟快速上手
      link: /guide/quickstart
    - theme: alt
      text: 🌐 在线演示
      link: /#live-demo
    - theme: alt
      text: 动态切片与工作流
      link: /guide/workflow-dag
    - theme: alt
      text: 生产部署
      link: /deploy/

features:
  - icon: ⏱️
    title: 定时、延迟与高阶治理
    details: 支持 6 位 Cron、同事务延迟与 bizKey 幂等；内置全节点广播、排除日历、配置审计回滚与防 SSRF 零代码 HttpJob。
    link: /guide/m2-governance-features
    linkText: 任务调度与高阶治理
  - icon: 🔀
    title: 动态切片与工作流编排
    details: 数据库集中状态机驱动海量动态切片与轻量工作流 DAG，支持条件路由、菱形汇聚与失败零重算断点续跑。
    link: /guide/workflow-dag
    linkText: 动态切片与 DAG 编排
  - icon: ⚡
    title: 单库起步，云原生升维
    details: 仅凭单关系库多活高可用（8 库方言）；按需零改造扩展零 DB 跨库 Worker、Redis 唤醒、外置日志检索与事件总线。
    link: /guide/cloud-native-plugins
    linkText: 架构演进与官方插件
  - icon: 🖥️
    title: 内置控制台与免登嵌入
    details: 单 Jar 自带 React 19 管理台、DAG 画布与 50k 实时日志；零自建账号/RBAC 表，支持独立态分级托管令牌与 iframe 免登融入宿主。
    link: /guide/console-guide
    linkText: 控制台与系统集成
---

<DocShot
  hero
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 调度控制台运行大盘（亮/暗双主题）"
  caption="单 Jar 内置 React 19 管理台（v1.1 / V004）——覆盖 7+1 视图（含条件日志检索与独立态访问令牌管理）、全局工作组切换与 Ctrl+K 命令面板，实时掌控窗口有效成功率、热表水位、ECharts 6 趋势、广播与动态切片进度、工作流编排画布及节点生命周期（点击放大预览）"
/>

<div class="home-section">

## 🌐 在线演示环境（零安装即刻体验） {#live-demo}

<p class="home-section-lead">官方云端已部署 <code>ateng-job-server v1.0.0</code>（PostgreSQL + S3 实时日志 + <code>ACCESS_TOKEN</code> 分级托管鉴权模式），后台定时巡检与 3 节点工作流 DAG 持续运行。复制下方纯只读体验令牌即可零安装观摩真实控制台与最小权限隔离效果。</p>

<div class="home-demo-card">
  <div class="home-demo-head">
    <div class="home-m3-card-title-group">
      <span class="home-m3-badge">v1.0.0 在线运行中</span>
      <h3>公网只读体验控制台（限定 <code>demo</code> 工作组）</h3>
    </div>
    <a class="home-demo-cta" href="http://103.236.89.156:38180/ateng-job/" target="_blank" rel="noopener noreferrer">打开在线控制台 ↗</a>
  </div>
  <p class="home-demo-desc">打开上方地址后，将以下体验令牌粘贴到登录页即可免注册解锁控制台（顶栏将自动显示「只读」与 <code>demo</code> 工作组徽标）：</p>

```text
ajk_p5XJdJlA-1QzFuzJNPH-rpN3zSWmmSNgLuG11JGlDfk
```

  <ul class="home-demo-meta">
    <li><strong>开放权限</strong>：仅授予 <code>ateng-job:read</code> 与 <code>ateng-job:log:read</code>，可完整浏览运行大盘 24h 趋势图、任务定义（<code>HttpJob</code> 表单 / Cron 预演 / 变更历史红绿 Diff）、排除日历、<code>@xyflow/react</code> 工作流画布与 7 态运行追踪、执行历史及 S3 日志导出。</li>
    <li><strong>严格拦截（<code>403</code>）</strong>：严格限定 <code>allowedWorkerGroups = ["demo"]</code> 且 <code>canManageTokens = false</code>，禁止一切新增/编辑/删除/启停/回滚、禁止手动触发/重跑/取消执行、禁止访问「访问令牌」管理页及非 <code>demo</code> 工作组。</li>
  </ul>
</div>

</div>

<div class="home-section">

## 从单库极简嵌入到云原生分布式编排中心

<p class="home-section-lead">小可零中间件嵌入业务进程 30 秒投产，大可零业务代码改造沿四大一等插件接缝平滑升维至跨库分布式调度与编排中心。</p>

<DocShot
  src="/images/charts/ateng-job-evolution-card.png"
  alt="AtengJob 嵌入式起步到云原生分布式编排中心演进路线卡片"
  caption="M1（v0.1.0）→ M2（v0.2.0）→ M3（v0.3.0）→ v1.0 GA / v1.1（V004）：12 张核心表（纯嵌入式零新增；独立态可选 SERVER_AUTH_V001 令牌单表）、10 大官方可选插件、0 内核重构"
/>

</div>

<div class="home-section">

## M3 核心可视化能力一览

<p class="home-section-lead">在保持单关系库零中间件起步体验的前提下，v1.0.0 GA 原生具备跨工作组轻量工作流 DAG 画布、三阶段动态切片零重算续跑与跨执行全文日志检索（所有截图均基于真实 PostgreSQL 16 + ClickHouse 集群采集，支持亮/暗双主题与点击放大）。</p>

<div class="home-m3-grid">
  <article class="home-m3-card home-m3-card--featured">
    <div class="home-m3-card-head">
      <div class="home-m3-card-title-group">
        <span class="home-m3-badge">轻量工作流 DAG</span>
        <h3>按需懒加载 @xyflow/react 编排画布、条件分支与断点续跑</h3>
      </div>
      <a class="home-m3-link" href="./guide/workflow-dag.html">查看工作流指南 →</a>
    </div>
    <p class="home-m3-card-desc">横跨多 <code>WorkerGroup</code> 自由编排 <code>TASK</code> / <code>CONDITION</code> / <code>DELAY</code> 节点与菱形汇聚，同时支持零反射 <code>RULE_TREE</code> 与可选 <code>CEL</code> 沙箱求值；运行失败后一键不可变断点续跑，已成功上游直接复用快照零重算。</p>
    <DocShot
      src="/images/screenshots/workflow-editor-light.png"
      dark-src="/images/screenshots/workflow-editor-dark.png"
      alt="AtengJob 轻量工作流 DAG 可视化画布与条件节点检查器（亮/暗双主题）"
      caption="跨 3 个 WorkerGroup 的 9 节点菱形日终清算工作流：左侧实时 DAG 画布与小地图，右侧 RULE_TREE / CEL 节点配置面板"
    />
  </article>

  <article class="home-m3-card">
    <div class="home-m3-card-head">
      <div class="home-m3-card-title-group">
        <span class="home-m3-badge">DynamicSharding</span>
        <h3>动态切片并行批处理与失败分片续跑</h3>
      </div>
      <a class="home-m3-link" href="./guide/dynamic-sharding.html">查看动态切片指南 →</a>
    </div>
    <p class="home-m3-card-desc"><code>SHARD_MAP → N × SHARD_TASK → SHARD_REDUCE</code> 三阶段数据库集中 Pull 状态机，失败后仅重跑故障分片，历史成功分片以 <code>复用快照</code> 零重算透传至汇聚阶段。</p>
    <DocShot
      src="/images/screenshots/execution-sharding-resumed.png"
      alt="动态切片不可变续跑执行详情与分片矩阵"
      caption="续跑实例完整复用 6 个既有成功分片快照，仅补跑 #2 / #5 两个失败分片并顺利完成 SHARD_REDUCE 汇总"
    />
  </article>

  <article class="home-m3-card">
    <div class="home-m3-card-head">
      <div class="home-m3-card-title-group">
        <span class="home-m3-badge">ES / ClickHouse</span>
        <h3>跨执行全文日志检索与租户/数据域强隔离</h3>
      </div>
      <a class="home-m3-link" href="./guide/cloud-native-plugins.html">查看云原生插件指南 →</a>
    </div>
    <p class="home-m3-card-desc">按需启用纯 JDK Elasticsearch 8/9 或 ClickHouse 日志插件即可解锁控制台「日志检索」条件视图，秒级检索跨工作组全量任务日志并一键直达关联执行详情。</p>
    <DocShot
      src="/images/screenshots/log-search-light.png"
      dark-src="/images/screenshots/log-search-dark.png"
      alt="AtengJob 跨执行全文日志检索视图（亮/暗双主题）"
      caption="按关键词、日志级别、工作组与时间窗跨 JobExecution 全文检索，默认开启自动换行并支持直跳执行详情抽屉"
    />
  </article>
</div>

</div>
