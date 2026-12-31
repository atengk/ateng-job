/**
 * Vite 构建与本地热更新代理配置（base: './' 保证单 Jar 内置静态 SPA 在任意 context-path 下正常加载）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { defineConfig, type Plugin } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';

/**
 * 构建期输出 chunk 模块图元数据至 node_modules/.cache（不落入 dist/ 与单 Jar），
 * 供 scripts/check-bundle.mjs 基于真实模块图断言首屏零 @xyflow/react 与 zustand 泄漏（ADR-0013）。
 */
function bundleGraphReportPlugin(): Plugin {
  const reportDir = resolve(import.meta.dirname, 'node_modules/.cache/ateng-job-console');
  const reportPath = resolve(reportDir, 'bundle-graph.json');
  return {
    name: 'ateng-job-bundle-graph-report',
    apply: 'build',
    generateBundle(_options, bundle) {
      const chunks: Array<{
        fileName: string;
        isEntry: boolean;
        imports: string[];
        dynamicImports: string[];
        moduleIds: string[];
      }> = [];
      const assets: Array<{ fileName: string }> = [];
      for (const item of Object.values(bundle)) {
        if (item.type === 'chunk') {
          chunks.push({
            fileName: item.fileName.replace(/\\/g, '/'),
            isEntry: Boolean(item.isEntry),
            imports: (item.imports ?? []).map((p) => p.replace(/\\/g, '/')),
            dynamicImports: (item.dynamicImports ?? []).map((p) => p.replace(/\\/g, '/')),
            moduleIds: (item.moduleIds ?? []).map((id) => id.replace(/\\/g, '/')),
          });
        } else {
          assets.push({ fileName: item.fileName.replace(/\\/g, '/') });
        }
      }
      mkdirSync(reportDir, { recursive: true });
      writeFileSync(reportPath, JSON.stringify({ chunks, assets }, null, 2), 'utf8');
    },
  };
}

const backendOrigin = process.env.VITE_BACKEND_ORIGIN ?? 'http://127.0.0.1:8080';
const consoleBasePath = (process.env.VITE_CONSOLE_BASE_PATH ?? '/ateng-job').replace(/\/+$/, '');
const apiPrefix = `${consoleBasePath}/api/v1`;

export default defineConfig({
  base: './',
  plugins: [react(), tailwindcss(), bundleGraphReportPlugin()],
  server: {
    port: Number(process.env.VITE_DEV_PORT ?? '5173'),
    strictPort: true,
    fs: {
      // 允许本地热更新解析顶层 ateng-job-embed-sdk 单一真源目录
      allow: ['..'],
    },
    proxy: {
      [apiPrefix]: {
        target: backendOrigin,
        changeOrigin: true,
      },
      // 兼容 dev 环境无尾斜杠前缀直接请求 /api/v1
      ...(apiPrefix !== '/api/v1'
        ? {
            '/api/v1': {
              target: backendOrigin,
              changeOrigin: true,
              rewrite: (path: string) => `${consoleBasePath}${path}`,
            },
          }
        : {}),
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    sourcemap: false,
  },
});
