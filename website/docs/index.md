---
layout: home

hero:
  name: "AtengJob"
  text: "嵌入式极简起步，云原生插件升维"
  tagline: "纯 Java 17/JDBC 零污染内核 · 单 Jar 内置 React 19 控制台与免登 iframe 嵌入 · 8 套多库方言与可扩展 SPI"
  image:
    src: /logo.svg
    alt: AtengJob Logo
  actions:
    - theme: brand
      text: 5 分钟快速上手
      link: /guide/quickstart
    - theme: alt
      text: 生产部署指南
      link: /deploy/

features:
  - icon: ⚡
    title: 零重中间件与虚拟线程内核
    details: 仅需单个关系数据库即可组成 Active-Active 多活集群；内核三模块仅依赖 JDK 17 + slf4j-api，全链路 ReentrantLock + Semaphore 原生兼容 JDK 21/25 虚拟线程。
  - icon: 🔒
    title: 编程动态管控与同事务延迟
    details: JobClient 原生支持动态增删改启停定时任务，TransactionalEnqueue 保障业务写库与 ONE_SHOT 延迟任务原子同提交，支持活跃 bizKey 幂等、改期与取消。
  - icon: 🖥️
    title: 单 Jar 控制台与双模安全嵌入
    details: 一套 React 19 产物同时服务独立部署（401 内存令牌解锁 / 网关信任头）与宿主免登 iframe 桥接 SDK，零自建用户表、6 项权限原子直接委派宿主体系。
  - icon: 🗄️
    title: 多库方言扩展与云原生接缝
    details: 内置 8 套数据库方言（PG/MySQL 8/MariaDB 走 SKIP LOCKED，达梦/金仓/Oracle 走 ANSI CAS），支持 ansi 兜底与 SqlDialectProvider SPI 扩展，并预留 M2/M3 四大插件接缝。
---

<DocShot
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob 运行大盘控制台预览"
  caption="真实运行态控制台预览（切换页面右上角主题按钮可实时体验浅色 / 深色双主题截图）"
  hero
/>
