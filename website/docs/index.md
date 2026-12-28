---
layout: home

hero:
  name: "ateng-job"
  text: "嵌入式极简起步，云原生插件升维"
  tagline: "Apache-2.0 全开源零商业墙 · 纯 Java 17/JDBC 零污染内核 · 单 Jar 内置现代 React 19 控制台与免登 iframe 嵌入"
  image:
    src: /logo.svg
    alt: ateng-job Logo
  actions:
    - theme: brand
      text: 5 分钟快速上手
      link: /guide/quickstart
    - theme: alt
      text: 15 分钟迁移指南
      link: /migration/
    - theme: alt
      text: GitHub 仓库
      link: https://github.com/atengk/ateng-job

features:
  - icon: ⚡
    title: 零重中间件极简起步
    details: 仅需单个关系数据库即可在业务进程内组成 Active-Active 多活集群，无需独立调度中心、Redis 或 ZooKeeper。
  - icon: 🔒
    title: 同事务延迟与幂等管控
    details: TransactionalEnqueue 让业务写库与 ONE_SHOT 延迟任务原子同提交/同回滚，支持活跃 bizKey 幂等、改期与取消。
  - icon: 🧩
    title: 纯 Java 17 与虚拟线程
    details: 核心三模块仅依赖 JDK 17 + slf4j-api，零 Spring / 零 ORM / 零 Lombok；全链路 ReentrantLock + Semaphore 兼容 JDK 21/25。
  - icon: 🖥️
    title: 一套控制台两用嵌入
    details: 单 Jar 内置静态 SPA（-Pbuild-ui）与免登 iframe 桥接 SDK，零自建用户表，6 项权限原子直接委派宿主体系。
  - icon: 🗄️
    title: 8 库方言与国产信创
    details: PG / MySQL 8 / MariaDB 走 FOR UPDATE SKIP LOCKED 快路径；达梦 DM8 / 人大金仓 / Oracle 走 ANSI CAS 降级并支持 DDL 导出。
  - icon: 🚀
    title: 四大接缝平滑升维
    details: 围绕执行传输、无状态唤醒、云原生日志与旁路事件接缝，M2/M3 无重构扩展 HTTP Pull、Redis、Loki/S3、动态切片与 JSON DAG。
---

<DocShot
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="ateng-job 运行大盘控制台预览"
  caption="真实运行态控制台预览（切换页面右上角主题按钮可实时体验浅色 / 深色双主题截图）"
  hero
/>

## 场景直达

| 你的目标 | 推荐阅读入口 |
| :--- | :--- |
| 评估与 XXL-JOB / Quartz / JobRunr / db-scheduler 的差异 | [为什么选择 ateng-job →](./guide/why-ateng-job.md) |
| 30 秒体验 Spring Boot 3.5 + H2 嵌入式闭环 | [5 分钟快速上手 →](./guide/quickstart.md) |
| 理解热冷双表、DB-Wins、租约自愈与 M1→M2→M3 路线 | [核心概念与架构原理 →](./guide/concepts.md) |
| 接入 `@AtengJob`、DTO 动态表单、同事务延迟与 SSE 日志 | [@AtengJob 与同事务入队 →](./guide/handlers-and-enqueue.md) |
| 对接 Spring Security / Sa-Token 与免登 `iframe` 门户 | [宿主权限与免登 iframe →](./guide/host-integration.md) |
| 通过 Fat Jar / Docker Compose / Helm / K8s 部署独立服务端 | [ateng-job-server 生产部署 →](./deploy/index.md) |
| 将存量 XXL-JOB / Quartz / `@Scheduled` 安全迁入 | [15 分钟迁移指南 →](./migration/index.md) |
| 查看后端自动同步的 21 个 REST / SSE 接口契约 | [OpenAPI 3.1.0 参考 →](./api/index.md) |
