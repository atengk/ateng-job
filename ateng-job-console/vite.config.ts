/**
 * Vite 构建与本地热更新代理配置（base: './' 保证单 Jar 内置静态 SPA 在任意 context-path 下正常加载）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';

const backendOrigin = process.env.VITE_BACKEND_ORIGIN ?? 'http://127.0.0.1:8080';
const consoleBasePath = (process.env.VITE_CONSOLE_BASE_PATH ?? '/ateng-job').replace(/\/+$/, '');
const apiPrefix = `${consoleBasePath}/api/v1`;

export default defineConfig({
  base: './',
  plugins: [react(), tailwindcss()],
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
