/**
 * @atengk/job-embed 单元测试配置。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.ts'],
    exclude: ['node_modules/**', 'dist/**'],
  },
});
