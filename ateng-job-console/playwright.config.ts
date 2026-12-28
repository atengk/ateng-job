/**
 * Playwright E2E 配置（接缝 3：驱动真实打包 SPA + 非根 context-path 后端）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { existsSync } from 'node:fs';
import { chromium, defineConfig } from '@playwright/test';

const port = process.env.E2E_PORT ?? '18088';
const systemChrome = 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const hasPlaywrightChromium = (() => {
  try {
    return existsSync(chromium.executablePath());
  } catch {
    return false;
  }
})();
const useSystemChrome = !process.env.CI && !hasPlaywrightChromium && existsSync(systemChrome);

export default defineConfig({
  testDir: './e2e',
  timeout: 45_000,
  expect: {
    timeout: 10_000,
  },
  fullyParallel: false,
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : [['list']],
  use: {
    baseURL: `http://127.0.0.1:${port}`,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    ...(useSystemChrome ? { channel: 'chrome' } : {}),
  },
  webServer: {
    command: 'node e2e/start-backend.mjs',
    url: `http://127.0.0.1:${port}/biz-app/ops-job/api/v1/bootstrap`,
    reuseExistingServer: !process.env.CI,
    timeout: 120_000,
  },
});
