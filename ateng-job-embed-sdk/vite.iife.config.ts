/**
 * @atengk/job-embed 浏览器全局 IIFE 产物构建配置（挂载 window.AtengJobEmbed）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { defineConfig } from 'vite';

export default defineConfig({
  build: {
    outDir: 'dist',
    emptyOutDir: false,
    sourcemap: false,
    lib: {
      entry: 'src/sdk.ts',
      name: 'AtengJobEmbed',
      formats: ['iife'],
      fileName: () => 'embed-sdk.js',
    },
  },
});
