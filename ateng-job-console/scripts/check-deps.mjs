/**
 * 校验控制台 package.json 依赖严格遵守 ADR-0005 白名单，并扫描 pnpm-lock.yaml 传递依赖黑名单。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { existsSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const ALLOWED_DEPENDENCIES = new Set([
  '@base-ui/react',
  '@tanstack/react-query',
  '@tanstack/react-table',
  '@tanstack/react-virtual',
  'echarts',
  'lucide-react',
  'react',
  'react-dom',
  'react-router',
]);

const ALLOWED_DEV_DEPENDENCIES = new Set([
  '@playwright/test',
  '@tailwindcss/vite',
  '@testing-library/jest-dom',
  '@testing-library/react',
  '@testing-library/user-event',
  '@types/node',
  '@types/react',
  '@types/react-dom',
  '@vitejs/plugin-react',
  'jsdom',
  'openapi-typescript',
  'tailwindcss',
  'typescript',
  'vite',
  'vitest',
]);

const FORBIDDEN_EXACT = new Set([
  'axios',
  'lodash',
  'lodash-es',
  'moment',
  'dayjs',
  'redux',
  'react-redux',
  'redux-saga',
  'redux-thunk',
  '@reduxjs/toolkit',
  'zustand',
  'react-jsonschema-form',
]);

const FORBIDDEN_PREFIXES = ['@formily/', '@rjsf/'];

function isForbiddenPackage(name) {
  const lower = name.toLowerCase();
  return FORBIDDEN_EXACT.has(lower) || FORBIDDEN_PREFIXES.some((prefix) => lower.startsWith(prefix));
}

const consoleDir = resolve(import.meta.dirname, '..');
const pkg = JSON.parse(readFileSync(resolve(consoleDir, 'package.json'), 'utf8'));
const violations = [];

for (const name of Object.keys(pkg.dependencies ?? {})) {
  if (isForbiddenPackage(name) || !ALLOWED_DEPENDENCIES.has(name)) {
    violations.push(`dependencies.${name}（不在 ADR-0005 白名单内）`);
  }
}

for (const name of Object.keys(pkg.devDependencies ?? {})) {
  if (isForbiddenPackage(name) || !ALLOWED_DEV_DEPENDENCIES.has(name)) {
    violations.push(`devDependencies.${name}（不在 ADR-0005 白名单内）`);
  }
}

for (const section of ['peerDependencies', 'optionalDependencies']) {
  for (const name of Object.keys(pkg[section] ?? {})) {
    if (isForbiddenPackage(name)) {
      violations.push(`${section}.${name}（命中黑名单）`);
    }
  }
}

// 同步扫描 pnpm-lock.yaml 的 packages 区段，阻断黑名单工具包经传递依赖混入
const lockPath = resolve(consoleDir, 'pnpm-lock.yaml');
if (existsSync(lockPath)) {
  const lockText = readFileSync(lockPath, 'utf8');
  let inPackages = false;
  for (const rawLine of lockText.split(/\r?\n/)) {
    if (rawLine === 'packages:') {
      inPackages = true;
      continue;
    }
    if (inPackages && /^[^\s]/.test(rawLine)) {
      break;
    }
    if (!inPackages) {
      continue;
    }
    const match = rawLine.match(/^  '?((?:@[^/\s]+\/)?[^@\s(':]+)@/);
    if (match && isForbiddenPackage(match[1])) {
      violations.push(`pnpm-lock.yaml:${match[1]}（传递依赖命中黑名单）`);
    }
  }
}

if (violations.length > 0) {
  console.error(`[FAIL] 触发前端依赖白名单/红线门禁（ADR-0005）:\n  - ${violations.join('\n  - ')}`);
  process.exit(1);
}

console.log('[OK] 前端依赖严格白名单与传递依赖黑名单检查通过。');
