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
    description: '嵌入式极简起步、插件化云原生升维的现代 Java 任务调度平台：仅需关系数据库即可运行，按需扩展跨库分布式集群、Redis 唤醒与 Loki/S3 日志',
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
        { icon: 'github', link: 'https://github.com/atengk/ateng-job' },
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
        copyright: 'Copyright © 2026 AtengJob Contributors',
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
