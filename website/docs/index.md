---
layout: home

hero:
  name: "AtengJob"
  text: "嵌入式极简起步、插件化云原生升维的现代 Java 任务调度平台"
  tagline: "默认仅需关系数据库即可嵌入运行并自带可视化控制台与实时日志；按需零重构升维跨库分布式调度中心、Redis 实时唤醒、Loki/S3 云原生日志与旁路事件总线。"
  image:
    src: /logo.svg
    alt: AtengJob Logo
  actions:
    - theme: brand
      text: 5 分钟快速上手
      link: /guide/quickstart
    - theme: alt
      text: 分布式集群与插件
      link: /guide/cloud-native-plugins
    - theme: alt
      text: 性能基准报告
      link: /reference/benchmarks
    - theme: alt
      text: 生产部署
      link: /deploy/

features:
  - icon: ⏱️
    title: 定时调度、同事务延迟与高阶治理
    details: 支持 6 位 Cron、同事务延迟入队、bizKey 幂等改期、BROADCAST 广播执行、ExclusionCalendar 排除日历、配置变更审计回滚与防 SSRF 零代码 HttpJob。
    link: /guide/m2-governance-features
    linkText: 任务调度与高阶治理
  - icon: ⚡
    title: 嵌入式零中间件起步，按需云原生升维
    details: 纯关系库即可组成多活高可用集群；零业务代码改造平滑接入零 DB 跨库 Worker、Lettuce Redis 无状态唤醒、Loki 3.0+ / S3 热缓冷归日志与 Kafka/RabbitMQ/RocketMQ 5.x 旁路事件。
    link: /guide/cloud-native-plugins
    linkText: 架构演进与官方插件
  - icon: 🖥️
    title: 内置控制台、实时日志与免登嵌入
    details: 单 Jar 自带 React 19 管理台、SSE 实时日志、JSON Schema 动态表单与指标告警；支持零表鉴权独立集群与免登 iframe 融入现有企业后台。
    link: /guide/console-guide
    linkText: 控制台与系统集成
---

<DocShot
  hero
  src="/images/screenshots/overview-light.png"
  dark-src="/images/screenshots/overview-dark.png"
  alt="AtengJob M2 调度控制台运行大盘（亮/暗双主题）"
  caption="单 Jar 内置 React 19 管理台——实时掌控窗口成功率、热表水位、ECharts 6 趋势、排除日历、广播进度与集群节点（点击放大预览）"
/>

<div style="max-width: 1152px; margin: 2.5rem auto 1rem; padding: 0 24px;">

## 从单库极简嵌入到云原生分布式中心

<DocShot
  src="/images/charts/ateng-job-evolution-card.png"
  alt="AtengJob M1 嵌入式起步到 M2 云原生分布式中心演进路线卡片"
  caption="小可零中间件嵌入业务进程 30 秒投产，大可零业务代码改造沿四大一等插件接缝平滑升维至跨库分布式调度中心"
/>

</div>
