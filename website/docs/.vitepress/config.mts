/**
 * ateng-job 官方 VitePress 文档站配置：
 * - GitHub Pages 项目子路径 /ateng-job/
 * - 简体中文单语 + 内置 MiniSearch 本地中文全文检索
 * - vitepress-plugin-mermaid 原生原理图渲染
 * - ignoreDeadLinks: false 硬拦截全站内部死链
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { defineConfig, type DefaultTheme } from 'vitepress';
import { withMermaid } from 'vitepress-plugin-mermaid';

const SITE_BASE = '/ateng-job/';

/**
 * 参考手册（/reference/ 与 /api/）共享导航分组，单源复用至顶栏下拉与左侧边栏，保持严格 1:1 对齐。
 */
const REFERENCE_GROUPS = [
  {
    text: '安装与配置',
    items: [
      { text: '下载、安装与官方制品仓库', link: '/reference/packages-and-releases' },
      { text: '版本兼容性与支持策略', link: '/reference/compatibility-and-support' },
      { text: '全量配置参考与场景模板', link: '/reference/configuration' },
      { text: '公开性能基准报告', link: '/reference/benchmarks' },
    ],
  },
  {
    text: 'API 与排错',
    items: [
      { text: 'OpenAPI 3.1.0 契约', link: '/api/' },
      { text: 'RFC 9457 错误码与 FAQ', link: '/reference/error-codes-and-faq' },
    ],
  },
] satisfies DefaultTheme.SidebarItem[] & DefaultTheme.NavItemChildren[];

export default withMermaid(
  defineConfig({
    lang: 'zh-CN',
    title: 'AtengJob',
    description: '现代 Java 任务调度与轻量编排平台｜仅需关系数据库即可嵌入式多活运行，内置 React 19 控制台、动态切片与工作流 DAG 断点续跑；按需零重构升维跨库分布式集群、Redis 唤醒、Loki/S3/ES/ClickHouse 日志与免登 iframe 嵌入',
    base: SITE_BASE,
    cleanUrls: false,
    ignoreDeadLinks: false,
    lastUpdated: true,
    appearance: true,

    head: [
      ['meta', { name: 'color-scheme', content: 'light dark' }],
      ['link', { rel: 'icon', type: 'image/svg+xml', href: `${SITE_BASE}favicon.svg` }],
      ['meta', { name: 'theme-color', content: '#0284c7' }],
    ],

    themeConfig: {
      logo: '/logo.svg',
      siteTitle: 'AtengJob',

      nav: [
        { text: '使用指南', link: '/guide/quickstart', activeMatch: '^/guide/' },
        { text: '生产部署', link: '/deploy/', activeMatch: '^/deploy/' },
        { text: '迁移指南', link: '/migration/', activeMatch: '^/migration/' },
        {
          text: '参考手册',
          activeMatch: '^(/reference/|/api/)',
          items: REFERENCE_GROUPS,
        },
        { text: '在线演示', link: '/#live-demo' },
      ],

      sidebar: {
        '/guide/': [
          {
            text: '开始了解',
            items: [
              { text: '为什么选择 AtengJob', link: '/guide/why-ateng-job' },
              { text: '5 分钟快速上手', link: '/guide/quickstart' },
              { text: '典型业务场景与选型矩阵', link: '/guide/scenarios' },
              { text: '核心概念与架构原理', link: '/guide/concepts' },
            ],
          },
          {
            text: '任务开发与调度语义',
            items: [
              { text: '@AtengJob 注解与任务模型', link: '/guide/job-annotations' },
              { text: '动态管控与同事务延迟', link: '/guide/handlers-and-enqueue' },
              { text: '并发控制、重试超时与自愈', link: '/guide/resilience-and-concurrency' },
              { text: '广播、排除日历、审计与 HttpJob', link: '/guide/m2-governance-features' },
              { text: '动态切片批处理（DynamicSharding）', link: '/guide/dynamic-sharding' },
              { text: '轻量工作流 DAG 与断点续跑', link: '/guide/workflow-dag' },
            ],
          },
          {
            text: '跨库分布式与云原生升维',
            items: [
              { text: '零 DB 跨库执行器与 HttpJobClient', link: '/guide/remote-worker' },
              { text: '官方云原生中间件插件指南', link: '/guide/cloud-native-plugins' },
            ],
          },
          {
            text: '控制台、安全与可观测性',
            items: [
              { text: '可视化控制台使用指南', link: '/guide/console-guide' },
              { text: '宿主权限、独立鉴权与多租户', link: '/guide/host-integration' },
              { text: '免登 iframe 与 @atengk/job-embed SDK', link: '/guide/embed-sdk' },
              { text: '可观测性、双通道日志与告警 SPI', link: '/guide/observability-and-alerts' },
            ],
          },
          {
            text: '底层扩展与纯 Java',
            items: [
              { text: '纯 Java 零 Spring 嵌入', link: '/guide/pure-java' },
              { text: '多库方言、扩展与 DBA 运维', link: '/guide/databases-and-dba' },
              { text: '核心 SPI 扩展与工程工具箱', link: '/guide/spi-and-tooling' },
            ],
          },
        ],
        '/deploy/': [
          {
            text: '部署规划',
            items: [
              { text: '部署总览与拓扑选型', link: '/deploy/' },
            ],
          },
          {
            text: '独立服务端',
            items: [
              { text: 'Fat Jar 与鉴权安全', link: '/deploy/fat-jar-and-auth' },
              { text: 'Docker 与 Compose 集群', link: '/deploy/docker-compose' },
              { text: 'Kubernetes（Helm 与 YAML）', link: '/deploy/kubernetes' },
              { text: '跨库云原生分布式集群实战', link: '/deploy/distributed-cluster' },
              { text: 'M3 编排与全局检索集群实战', link: '/deploy/m3-orchestration' },
            ],
          },
          {
            text: '嵌入式生产实战',
            items: [
              { text: '嵌入式多副本集群与 Failover', link: '/deploy/embedded-cluster' },
            ],
          },
        ],
        '/migration/': [
          {
            text: '平滑升级与 15 分钟迁移',
            items: [
              { text: '迁移总览与灰度清单', link: '/migration/' },
              { text: '从 1.0.0 升级至 1.1.0 (V004)', link: '/migration/v1.0-to-v1.1' },
              { text: '从 0.3.x 升级至 1.0.0', link: '/migration/v0.3-to-v1.0' },
              { text: '从 M2 (V002) 升级至 M3 (V003)', link: '/migration/v002-to-v003' },
              { text: '从 M1 (V001) 升级至 M2 (V002)', link: '/migration/v001-to-v002' },
              { text: '从 XXL-JOB 迁移', link: '/migration/from-xxl-job' },
              { text: '从 Quartz 迁移', link: '/migration/from-quartz' },
              { text: '从 @Scheduled 迁移', link: '/migration/from-scheduled' },
            ],
          },
        ],
        '/api/': REFERENCE_GROUPS,
        '/reference/': REFERENCE_GROUPS,
      },

      socialLinks: [
        {
          // 纯 fill 路径地球图标，兼容 VPSocialLink 的 fill: currentColor 规则并匹配 GitHub 图标视觉重量
          icon: {
            svg: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" aria-hidden="true"><path d="M11.99 2C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2m6.93 6h-2.95a15.7 15.7 0 0 0-1.38-3.56A8.03 8.03 0 0 1 18.92 8M12 4.04c.83 1.2 1.48 2.53 1.91 3.96h-3.82c.43-1.43 1.08-2.76 1.91-3.96M4.26 14C4.1 13.36 4 12.69 4 12s.1-1.36.26-2h3.38c-.08.66-.14 1.32-.14 2s.06 1.34.14 2zm.82 2h2.95c.32 1.25.78 2.45 1.38 3.56A7.99 7.99 0 0 1 5.08 16m2.95-8H5.08a7.99 7.99 0 0 1 4.33-3.56A15.7 15.7 0 0 0 8.03 8M12 19.96c-.83-1.2-1.48-2.53-1.91-3.96h3.82c-.43 1.43-1.08 2.76-1.91 3.96M14.34 14H9.66c-.09-.66-.16-1.32-.16-2s.07-1.35.16-2h4.68c.09.65.16 1.32.16 2s-.07 1.34-.16 2m.25 5.56c.6-1.11 1.06-2.31 1.38-3.56h2.95a8.03 8.03 0 0 1-4.33 3.56M16.36 14c.08-.66.14-1.32.14-2s-.06-1.34-.14-2h3.38c.16.64.26 1.31.26 2s-.1 1.36-.26 2z"/></svg>',
          },
          link: 'https://atengk.github.io/',
          ariaLabel: 'Ateng 主站',
        },
        { icon: 'github', link: 'https://github.com/atengk/ateng-job', ariaLabel: 'GitHub 仓库' },
      ],

      editLink: {
        pattern: 'https://github.com/atengk/ateng-job/edit/main/website/docs/:path',
        text: '在 GitHub 上编辑此页',
      },

      lastUpdated: {
        text: '最后更新',
      },

      docFooter: {
        prev: '上一页',
        next: '下一页',
      },

      outline: {
        level: [2, 3],
        label: '本页目录',
      },

      returnToTopLabel: '回到顶部',
      sidebarMenuLabel: '菜单',
      darkModeSwitchLabel: '外观主题',
      lightModeSwitchTitle: '切换至浅色模式',
      darkModeSwitchTitle: '切换至深色模式',

      footer: {
        message: '现代 Java 定时与延迟任务调度框架 · AtengJob 官方文档',
        copyright: 'Copyright © 2026-2027 AtengJob Contributors',
      },

      search: {
        provider: 'local',
        options: {
          locales: {
            root: {
              translations: {
                button: {
                  buttonText: '搜索文档',
                  buttonAriaLabel: '搜索文档',
                },
                modal: {
                  noResultsText: '未找到相关内容',
                  resetButtonTitle: '清除查询条件',
                  footer: {
                    selectText: '选择',
                    navigateText: '切换',
                    closeText: '关闭',
                  },
                },
              },
            },
          },
        },
      },
    },

    // Markdown 表格统一包裹零抖动卡片外壳与溢出增强容器（短表零工具栏噪音，宽表自动激活滚动引导与宽屏弹窗）
    markdown: {
      config(md) {
        const defaultTableOpen =
          md.renderer.rules.table_open ??
          ((tokens, idx, options, _env, self) => self.renderToken(tokens, idx, options));
        const defaultTableClose =
          md.renderer.rules.table_close ??
          ((tokens, idx, options, _env, self) => self.renderToken(tokens, idx, options));

        md.renderer.rules.table_open = (tokens, idx, options, env, self) => {
          return (
            '<div class="vp-table-card" data-vp-table-card>' +
            '<div class="vp-table-bar" hidden>' +
            '<div class="vp-table-bar-meta">' +
            '<span class="vp-table-bar-pill" data-vp-table-meta>宽表</span>' +
            '<span class="vp-table-bar-hint">支持左右滑动或展开宽屏查看</span>' +
            '</div>' +
            '<div class="vp-table-bar-actions">' +
            '<button type="button" class="vp-table-bar-btn" data-vp-table-scroll="prev" aria-label="向左滚动表格" title="向左滚动">‹</button>' +
            '<button type="button" class="vp-table-bar-btn" data-vp-table-scroll="next" aria-label="向右滚动表格" title="向右滚动">›</button>' +
            '<button type="button" class="vp-table-bar-btn vp-table-bar-btn-primary" data-vp-table-expand aria-label="宽屏查看完整表格" title="宽屏查看">宽屏 ⤢</button>' +
            '</div>' +
            '</div>' +
            '<div class="vp-table-frame">' +
            '<div class="vp-table-scroller" tabindex="0" role="region" aria-label="数据表格">' +
            defaultTableOpen(tokens, idx, options, env, self)
          );
        };

        md.renderer.rules.table_close = (tokens, idx, options, env, self) => {
          return `${defaultTableClose(tokens, idx, options, env, self)}</div></div></div>`;
        };
      },
    },

    // Mermaid 亮/暗双主题色板统一由 theme/MermaidCanvas.vue 交互式矢量画板管理
    mermaid: {},
    mermaidPlugin: {
      class: 'mermaid-diagram',
    },
  }),
);
