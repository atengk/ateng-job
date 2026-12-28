---
layout: home

hero:
  name: "AtengJob"
  text: "嵌入式极简起步，云原生插件升维"
  tagline: "纯 Java 17/JDBC 零污染内核 · 单 Jar 内置 React 19 控制台与 @atengk/job-embed 免登嵌入 · 8 套多库方言与可扩展 SPI"
  image:
    src: /logo.svg
    alt: AtengJob Logo
  actions:
    - theme: brand
      text: 5 分钟快速上手
      link: /guide/quickstart
    - theme: alt
      text: 下载与官方制品
      link: /reference/packages-and-releases
    - theme: alt
      text: 配置参考与场景模板
      link: /reference/configuration
    - theme: alt
      text: 生产部署指南
      link: /deploy/

features:
  - icon: ⚡
    title: 零重中间件与虚拟线程内核
    details: 仅需单个关系数据库即可组成 Active-Active 多活集群；内核三模块仅依赖 JDK 17 + slf4j-api，全链路 ReentrantLock + Semaphore 原生兼容 JDK 21/25 虚拟线程。
    link: /guide/pure-java
    linkText: 纯 Java 与虚拟线程
  - icon: 🔒
    title: 编程动态管控与同事务延迟
    details: JobClient 完整支持动态增删改启停与不可变重跑，TransactionalEnqueue 保障业务写库与 ONE_SHOT 延迟任务原子同提交，支持活跃 bizKey 幂等、改期与取消。
    link: /guide/handlers-and-enqueue
    linkText: 动态管控与同事务实战
  - icon: 🖥️
    title: 单 Jar 控制台与双模安全嵌入
    details: 一套 React 19 产物服务独立部署（401 内存令牌解锁 / 网关信任头）与免登 iframe（单 Jar IIFE 与 npm @atengk/job-embed 双形态），支持侧栏三态与零表 6 项权限原子。
    link: /guide/console-guide
    linkText: 控制台与嵌入指南
  - icon: 📊
    title: 双通道日志、指标与三阶告警
    details: 内置 50,000 行截断 SSE 实时日志与 Logback MDC 桥接、Micrometer 9 项指标、W3C traceparent 跨节点追踪透传、启动诊断及三阶防风暴 ExecutionEventSink 告警。
    link: /guide/observability-and-alerts
    linkText: 可观测性与告警手册
  - icon: 🗄️
    title: 多库方言扩展与 DBA 零 DDL 规范
    details: 内置 8 套方言（PG/MySQL 8/MariaDB 走 SKIP LOCKED，达梦/金仓/Oracle 走 ANSI CAS），支持协议兼容映射、ansi 兜底与 SqlDialectProvider SPI，并支持导出全方言 DDL。
    link: /guide/databases-and-dba
    linkText: 多库与 DBA 运维
  - icon: 🧩
    title: 多场景开箱模板与 15 分钟迁移
    details: 提供 9 大业务场景选型矩阵、6 套可复制生产配置模板、3 个完整可运行示例工程，以及面向 XXL-JOB / Quartz / @Scheduled 的灰度双跑迁移指南。
    link: /guide/scenarios
    linkText: 查看典型业务场景
---

<DocShot
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 运行大盘控制台预览"
  caption="真实运行态控制台预览（切换页面右上角主题按钮可实时体验浅色 / 深色双主题截图，左侧支持侧栏展开 / 折叠图标栏 / 嵌入隐藏三态）"
  hero
/>
