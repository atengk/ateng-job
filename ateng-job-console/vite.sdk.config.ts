/**
 * 宿主侧免登 iframe 桥接 SDK 独立 IIFE 构建配置（输出 dist/embed-sdk.js）。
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
      entry: 'src/embed/sdk.ts',
      name: 'AtengJobEmbed',
      formats: ['iife'],
      fileName: () => 'embed-sdk.js',
    },
  },
});
