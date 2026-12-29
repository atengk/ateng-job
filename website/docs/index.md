---
layout: home

hero:
  name: "AtengJob"
  text: "现代 Java 定时与延迟任务调度框架"
  tagline: "仅需关系数据库即可运行，内置可视化控制台与实时日志；支持 Cron 定时、同事务延迟任务与多节点高可用，可内嵌业务系统或独立部署。"
  image:
    src: /logo.svg
    alt: AtengJob Logo
  actions:
    - theme: brand
      text: 5 分钟快速上手
      link: /guide/quickstart
    - theme: alt
      text: 下载与安装
      link: /reference/packages-and-releases
    - theme: alt
      text: 配置模板
      link: /reference/configuration
    - theme: alt
      text: 生产部署
      link: /deploy/

features:
  - icon: ⏱️
    title: 定时调度与同事务延迟任务
    details: 支持秒级 Cron、固定频率/延迟、手动触发与代码动态增删改启停；支持与业务写库同事务原子入队延迟任务，内置防重叠、自动重试、超时中断与 bizKey 幂等。
    link: /guide/handlers-and-enqueue
    linkText: 任务开发与延迟调度
  - icon: ⚡
    title: 零重中间件，纯数据库多活高可用
    details: 无需 Redis 或 ZooKeeper，单个关系数据库即可组成多节点抢占集群与宕机自动接管；兼容 JDK 17~25 虚拟线程，内置 PG / MySQL / 达梦 / 金仓 / Oracle 等 8 套方言及扩展 SPI。
    link: /guide/databases-and-dba
    linkText: 多活架构与多库支持
  - icon: 🖥️
    title: 内置控制台、实时日志与免登嵌入
    details: 单 Jar 自带任务管理台、执行历史、SSE 实时日志、指标与防风暴告警；支持独立服务端部署，也可零用户表免登 iframe 无缝融入现有企业后台并复用宿主权限。
    link: /guide/console-guide
    linkText: 控制台与系统集成
---
