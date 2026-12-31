/**
 * 校验控制台 package.json 依赖严格遵守 ADR-0005 / ADR-0013 白名单，
 * 扫描 pnpm-lock.yaml 传递依赖黑名单（精准仅放行 @xyflow/react 内部传递的 zustand），
 * 并静态扫描 src/ 业务源码禁止直接 import zustand 或其他黑名单包。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { extname, join, relative, resolve } from 'node:path';

const ALLOWED_DEPENDENCIES = new Set([
  '@base-ui/react',
  '@tanstack/react-query',
  '@tanstack/react-table',
  '@tanstack/react-virtual',
  '@xyflow/react',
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
  'dagre',
  '@dagrejs/dagre',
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

/**
 * ADR-0013 精准传递豁免表：仅允许指定黑名单包作为特定白名单包的内部传递依赖存在，
 * 仍严格禁止在 package.json 声明或被任何 src/ 业务源码 import。
 */
const ALLOWED_TRANSITIVE_PARENTS = new Map([
  ['zustand', new Set(['@xyflow/react'])],
]);

function isForbiddenPackage(name) {
  const lower = name.toLowerCase();
  return FORBIDDEN_EXACT.has(lower) || FORBIDDEN_PREFIXES.some((prefix) => lower.startsWith(prefix));
}

function walkSourceFiles(dir, out = []) {
  if (!existsSync(dir)) return out;
  for (const entry of readdirSync(dir)) {
    const fullPath = join(dir, entry);
    const st = statSync(fullPath);
    if (st.isDirectory()) {
      walkSourceFiles(fullPath, out);
    } else if (['.ts', '.tsx', '.js', '.jsx', '.mjs', '.cjs'].includes(extname(entry))) {
      out.push(fullPath);
    }
  }
  return out;
}

/**
 * 从源码文本提取所有静态/动态导入与 require 的包名（剔除注释干扰后匹配模块说明符）。
 */
function extractImportedSpecifiers(sourceText) {
  const withoutComments = sourceText
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/^\s*\/\/.*$/gm, '');
  const specs = [];
  const patterns = [
    /\b(?:import|export)(?:\s+[^'"]*?\s+from\s*|\s*\{[^}]*\}\s*from\s*|\s*\*\s*as\s+[A-Za-z_$][\w$]*\s*from\s*|\s*)['"]([^'"]+)['"]/g,
    /\bimport\s*\(\s*['"]([^'"]+)['"]\s*\)/g,
    /\brequire\s*\(\s*['"]([^'"]+)['"]\s*\)/g,
  ];
  for (const pattern of patterns) {
    for (const match of withoutComments.matchAll(pattern)) {
      specs.push(match[1]);
    }
  }
  return specs;
}

function toPackageName(specifier) {
  if (!specifier || specifier.startsWith('.') || specifier.startsWith('/') || specifier.startsWith('node:')) {
    return null;
  }
  if (specifier.startsWith('@')) {
    const parts = specifier.split('/');
    return parts.length >= 2 ? `${parts[0]}/${parts[1]}` : specifier;
  }
  return specifier.split('/')[0];
}

const consoleDir = resolve(import.meta.dirname, '..');
const pkg = JSON.parse(readFileSync(resolve(consoleDir, 'package.json'), 'utf8'));
const violations = [];

// 1. 校验 package.json 直接声明依赖严格落在白名单且零黑名单
for (const name of Object.keys(pkg.dependencies ?? {})) {
  if (isForbiddenPackage(name) || !ALLOWED_DEPENDENCIES.has(name)) {
    violations.push(`dependencies.${name}（不在 ADR-0005 / ADR-0013 白名单内）`);
  }
}

for (const name of Object.keys(pkg.devDependencies ?? {})) {
  if (isForbiddenPackage(name) || !ALLOWED_DEV_DEPENDENCIES.has(name)) {
    violations.push(`devDependencies.${name}（不在 ADR-0005 / ADR-0013 白名单内）`);
  }
}

for (const section of ['peerDependencies', 'optionalDependencies']) {
  for (const name of Object.keys(pkg[section] ?? {})) {
    if (isForbiddenPackage(name)) {
      violations.push(`${section}.${name}（命中黑名单）`);
    }
  }
}

// 2. 扫描 src/ 全部业务源码，禁止直接 import zustand 或任意黑名单依赖
const srcDir = resolve(consoleDir, 'src');
for (const filePath of walkSourceFiles(srcDir)) {
  const content = readFileSync(filePath, 'utf8');
  for (const spec of extractImportedSpecifiers(content)) {
    const pkgName = toPackageName(spec);
    if (pkgName && isForbiddenPackage(pkgName)) {
      violations.push(`src/${relative(srcDir, filePath).replace(/\\/g, '/')}: 禁止直接导入黑名单依赖 "${spec}"`);
    }
  }
}

// 3. 扫描 pnpm-lock.yaml 的 packages 与 snapshots 区段，验证仅放行 @xyflow/react 内部传递的 zustand
const lockPath = resolve(consoleDir, 'pnpm-lock.yaml');
if (existsSync(lockPath)) {
  const lockText = readFileSync(lockPath, 'utf8');
  const lines = lockText.split(/\r?\n/);

  // 3a. 解析 snapshots 区段：记录每个包的直接依赖父节点集合
  const dependentsOf = new Map();
  let inSnapshots = false;
  let currentParentPkg = null;
  let inDepsBlock = false;
  for (const rawLine of lines) {
    if (rawLine === 'snapshots:') {
      inSnapshots = true;
      currentParentPkg = null;
      inDepsBlock = false;
      continue;
    }
    if (inSnapshots && /^[^\s]/.test(rawLine)) {
      break;
    }
    if (!inSnapshots) {
      continue;
    }
    const parentMatch = rawLine.match(/^  '?((?:@[^/\s]+\/)?[^@\s(':]+)@/);
    if (parentMatch) {
      currentParentPkg = parentMatch[1];
      inDepsBlock = false;
      continue;
    }
    if (/^    (?:dependencies|optionalDependencies):$/.test(rawLine)) {
      inDepsBlock = true;
      continue;
    }
    if (/^    \S/.test(rawLine)) {
      inDepsBlock = false;
      continue;
    }
    if (inDepsBlock && currentParentPkg) {
      const depMatch = rawLine.match(/^      '?((?:@[^/\s':]+\/)?[^:\s']+)'?:/);
      if (depMatch) {
        const depName = depMatch[1].toLowerCase();
        if (!dependentsOf.has(depName)) {
          dependentsOf.set(depName, new Set());
        }
        dependentsOf.get(depName).add(currentParentPkg.toLowerCase());
      }
    }
  }

  // 3b. 扫描 packages 区段：黑名单依赖若不在精准传递豁免范围或存在非豁免父依赖即阻断
  let inPackages = false;
  for (const rawLine of lines) {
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
    if (!match) {
      continue;
    }
    const pkgName = match[1];
    const lower = pkgName.toLowerCase();
    if (!isForbiddenPackage(pkgName)) {
      continue;
    }
    const allowedParents = ALLOWED_TRANSITIVE_PARENTS.get(lower);
    if (!allowedParents) {
      violations.push(`pnpm-lock.yaml:${pkgName}（传递依赖命中黑名单）`);
      continue;
    }
    const actualParents = dependentsOf.get(lower) ?? new Set();
    if (actualParents.size === 0) {
      violations.push(`pnpm-lock.yaml:${pkgName}（命中黑名单且无法追溯至允许的内部传递父包）`);
      continue;
    }
    for (const parent of actualParents) {
      if (!allowedParents.has(parent)) {
        violations.push(
          `pnpm-lock.yaml:${pkgName}（仅允许作为 ${Array.from(allowedParents).join('/')} 内部传递依赖，检测到非法父依赖 ${parent}）`,
        );
      }
    }
  }
}

if (violations.length > 0) {
  console.error(`[FAIL] 触发前端依赖白名单/红线门禁（ADR-0005 / ADR-0013）:\n  - ${violations.join('\n  - ')}`);
  process.exit(1);
}

console.log('[OK] 前端依赖严格白名单、源码禁引 zustand 与传递依赖黑名单检查通过。');
