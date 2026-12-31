---
layout: home

hero:
  name: "AtengJob"
  text: "嵌入式极简起步、插件化云原生升维的现代 Java 任务调度平台"
  tagline: "默认仅需关系数据库即可嵌入运行并自带可视化控制台与实时日志；内置动态切片与轻量工作流 DAG 断点续跑，按需零重构升维跨库分布式中心、Redis 唤醒、Loki/S3/ES/ClickHouse 日志与 CEL 沙箱。"
  image:
    src: /logo.svg
    alt: AtengJob Logo
  actions:
    - theme: brand
      text: 5 分钟快速上手
      link: /guide/quickstart
    - theme: alt
      text: 动态切片与工作流 DAG
      link: /guide/workflow-dag
    - theme: alt
      text: 分布式集群与插件
      link: /guide/cloud-native-plugins
    - theme: alt
      text: 生产部署
      link: /deploy/

features:
  - icon: ⏱️
    title: 定时调度、同事务延迟与高阶治理
    details: 支持 6 位 Cron、同事务延迟入队、bizKey 幂等改期、BROADCAST 全节点广播、ExclusionCalendar 排除日历、配置变更审计回滚与防 SSRF 零代码 HttpJob。
    link: /guide/m2-governance-features
    linkText: 任务调度与高阶治理
  - icon: 🔀
    title: 动态切片批处理与轻量工作流 DAG
    details: 基于数据库集中状态机提供 SHARD_MAP/TASK/REDUCE 动态切片、失败分片不可变续跑、零反射 RULE_TREE + CEL 沙箱条件分支、菱形汇聚与零重算断点续跑。
    link: /guide/workflow-dag
    linkText: 动态切片与 DAG 编排
  - icon: ⚡
    title: 零中间件起步，按需云原生升维
    details: 纯关系库即可多活高可用；零业务代码改造平滑接入零 DB 跨库 Worker、Redis 无状态唤醒、Loki/S3/ES/ClickHouse 外置日志与跨执行全文检索、以及 4 类旁路事件总线。
    link: /guide/cloud-native-plugins
    linkText: 架构演进与官方插件
  - icon: 🖥️
    title: 内置控制台、实时日志与免登嵌入
    details: 单 Jar 自带 React 19 管理台、按需懒加载 @xyflow/react 工作流画布、50k 虚拟滚动 SSE 日志与跨执行检索；支持零表鉴权独立集群与免登 iframe 融入现有企业后台。
    link: /guide/console-guide
    linkText: 控制台与系统集成
---

<DocShot
  hero
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 调度控制台运行大盘（亮/暗双主题）"
  caption="单 Jar 内置 React 19 管理台——实时掌控窗口成功率、热表水位、ECharts 6 趋势、广播与切片进度、工作流编排画布及集群节点（点击放大预览）"
/>

<div style="max-width: 1152px; margin: 2.5rem auto 1rem; padding: 0 24px;">

## 从单库极简嵌入到云原生分布式编排中心

<DocShot
  src="/images/charts/ateng-job-evolution-card.png"
  alt="AtengJob 嵌入式起步到云原生分布式编排中心演进路线卡片"
  caption="小可零中间件嵌入业务进程 30 秒投产，大可零业务代码改造沿四大一等插件接缝平滑升维至跨库分布式调度与编排中心"
/>

</div>
