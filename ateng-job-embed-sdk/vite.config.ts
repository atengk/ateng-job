/**
 * @atengk/job-embed ESM 与 CJS 双格式库构建配置。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { defineConfig } from 'vite';

export default defineConfig({
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    sourcemap: false,
    lib: {
      entry: 'src/index.ts',
      formats: ['es', 'cjs'],
      fileName: (format) => (format === 'es' ? 'index.mjs' : 'index.cjs'),
    },
  },
});
