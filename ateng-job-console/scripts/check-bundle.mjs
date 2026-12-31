/**
 * Vite 构建分包断言门禁（ADR-0013）：
 * 1. 基于 Vite generateBundle 生成的真实模块图（bundle-graph.json）沿静态 imports BFS 追踪全部首屏同步 chunk，
 *    断言零 @xyflow/react、@xyflow/system、zustand、d3-zoom、d3-drag 模块落入首屏主包；
 * 2. 断言 @xyflow/react、@xyflow/system 与 zustand 100% 落在仅由 dynamicImports 可达的异步懒加载 chunk 中；
 * 3. 双重核验 dist/index.html 与实际打包产物（兼容压缩态静态 import 语法），确保首屏 JS/CSS 零 react-flow__ 样式，
 *    且存在独立的异步懒加载 @xyflow/react JS 与 CSS chunk。
 *
 * @author Ateng
 * @since 2026-12-31
 */
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { dirname, posix, resolve } from 'node:path';

const consoleDir = resolve(import.meta.dirname, '..');
const distDir = resolve(consoleDir, 'dist');
const indexHtmlPath = resolve(distDir, 'index.html');
const graphReportPath = resolve(consoleDir, 'node_modules/.cache/ateng-job-console/bundle-graph.json');

if (!existsSync(indexHtmlPath)) {
  console.error(`[FAIL] 未找到构建产物 ${indexHtmlPath}，请先执行 vite build。`);
  process.exit(1);
}

if (!existsSync(graphReportPath)) {
  console.error(`[FAIL] 未找到构建模块图报告 ${graphReportPath}，请先执行 vite build。`);
  process.exit(1);
}

const indexHtml = readFileSync(indexHtmlPath, 'utf8');
const bundleGraph = JSON.parse(readFileSync(graphReportPath, 'utf8'));

function normalizeAssetRelPath(rawHref) {
  return rawHref.replace(/^\.\//, '').replace(/^\//, '').split('?')[0].split('#')[0];
}

// ===== 1. 基于真实 Rollup/Rolldown 模块图校验首屏零 @xyflow / zustand 泄漏 =====

const violations = [];
const chunkByFile = new Map();
for (const chunk of bundleGraph.chunks ?? []) {
  chunkByFile.set(chunk.fileName, chunk);
}

const graphInitialChunks = new Set();
const graphQueue = (bundleGraph.chunks ?? []).filter((c) => c.isEntry).map((c) => c.fileName);
if (graphQueue.length === 0) {
  violations.push('bundle-graph.json 未检测到任何 isEntry=true 首屏入口 chunk');
}

while (graphQueue.length > 0) {
  const fileName = graphQueue.shift();
  if (!fileName || graphInitialChunks.has(fileName)) continue;
  graphInitialChunks.add(fileName);
  const chunk = chunkByFile.get(fileName);
  for (const imp of chunk?.imports ?? []) {
    if (!graphInitialChunks.has(imp)) {
      graphQueue.push(imp);
    }
  }
}

// 收集所有从入口经至少一次 dynamicImports 可达的异步 chunk（含其静态依赖）
const dynamicSeedQueue = [];
for (const chunk of bundleGraph.chunks ?? []) {
  for (const dyn of chunk.dynamicImports ?? []) {
    dynamicSeedQueue.push(dyn);
  }
}
const dynamicReachableChunks = new Set();
while (dynamicSeedQueue.length > 0) {
  const fileName = dynamicSeedQueue.shift();
  if (!fileName || dynamicReachableChunks.has(fileName)) continue;
  dynamicReachableChunks.add(fileName);
  const chunk = chunkByFile.get(fileName);
  for (const next of [...(chunk?.imports ?? []), ...(chunk?.dynamicImports ?? [])]) {
    if (!dynamicReachableChunks.has(next)) {
      dynamicSeedQueue.push(next);
    }
  }
}

const FORBIDDEN_INITIAL_MODULE_PATTERN = /\/node_modules\/(?:@xyflow\/|zustand\/|d3-zoom\/|d3-drag\/)/i;
const TRACKED_LAZY_PACKAGES = [
  { name: '@xyflow/react', pattern: /\/node_modules\/@xyflow\/react\//i },
  { name: '@xyflow/system', pattern: /\/node_modules\/@xyflow\/system\//i },
  { name: 'zustand', pattern: /\/node_modules\/zustand\//i },
];

const lazyPackageChunkMap = new Map(TRACKED_LAZY_PACKAGES.map((p) => [p.name, new Set()]));

for (const chunk of bundleGraph.chunks ?? []) {
  const isInitial = graphInitialChunks.has(chunk.fileName);
  const moduleIds = chunk.moduleIds ?? [];

  if (isInitial) {
    for (const modId of moduleIds) {
      if (FORBIDDEN_INITIAL_MODULE_PATTERN.test(modId)) {
        violations.push(`首屏同步 chunk [${chunk.fileName}] 严禁包含模块: ${modId}`);
      }
    }
  }

  for (const pkg of TRACKED_LAZY_PACKAGES) {
    if (moduleIds.some((modId) => pkg.pattern.test(modId))) {
      lazyPackageChunkMap.get(pkg.name).add(chunk.fileName);
      if (isInitial) {
        violations.push(`禁止 ${pkg.name} 落入首屏同步 chunk [${chunk.fileName}]`);
      } else if (!dynamicReachableChunks.has(chunk.fileName)) {
        violations.push(`${pkg.name} 所在 chunk [${chunk.fileName}] 未通过 dynamicImports 按需懒加载`);
      }
    }
  }
}

for (const pkg of TRACKED_LAZY_PACKAGES) {
  const chunks = Array.from(lazyPackageChunkMap.get(pkg.name));
  if (chunks.length === 0) {
    violations.push(`未在异步懒加载 chunk 中检测到 ${pkg.name} 模块（请确认构建产物完整）`);
  }
}

// ===== 2. 双重核验 dist/index.html 静态资源与压缩后物理 JS / CSS 产物 =====

const initialJsFiles = new Set();
const initialCssFiles = new Set();

for (const match of indexHtml.matchAll(/<script\b[^>]*\bsrc=["']([^"']+)["'][^>]*>/gi)) {
  initialJsFiles.add(normalizeAssetRelPath(match[1]));
}
for (const match of indexHtml.matchAll(/<link\b[^>]*\brel=["']modulepreload["'][^>]*\bhref=["']([^"']+)["'][^>]*>/gi)) {
  initialJsFiles.add(normalizeAssetRelPath(match[1]));
}
for (const match of indexHtml.matchAll(/<link\b[^>]*\bhref=["']([^"']+)["'][^>]*\brel=["']modulepreload["'][^>]*>/gi)) {
  initialJsFiles.add(normalizeAssetRelPath(match[1]));
}
for (const match of indexHtml.matchAll(/<link\b[^>]*\brel=["']stylesheet["'][^>]*\bhref=["']([^"']+)["'][^>]*>/gi)) {
  initialCssFiles.add(normalizeAssetRelPath(match[1]));
}
for (const match of indexHtml.matchAll(/<link\b[^>]*\bhref=["']([^"']+)["'][^>]*\brel=["']stylesheet["'][^>]*>/gi)) {
  initialCssFiles.add(normalizeAssetRelPath(match[1]));
}

// 匹配压缩与非压缩静态 ES import（覆盖 import{...}from"./a.js" / import*as x from"./a.js" / import"./a.js"，排除动态 import(）
const STATIC_RELATIVE_IMPORT_RE =
  /\bimport(?:\s*\{[^}]*\}\s*from\s*|\s*\*\s*as\s+[A-Za-z_$][\w$]*\s*from\s*|\s+[A-Za-z_$][\w$,\s*{}]*?\s*from\s*|\s*)['"](\.[^'"]+\.js)['"]/g;

const visitedInitialJs = new Set();
const jsQueue = Array.from(initialJsFiles);
while (jsQueue.length > 0) {
  const rel = jsQueue.shift();
  if (!rel || visitedInitialJs.has(rel)) continue;
  const abs = resolve(distDir, rel);
  if (!existsSync(abs)) continue;
  visitedInitialJs.add(rel);
  const code = readFileSync(abs, 'utf8');
  for (const m of code.matchAll(STATIC_RELATIVE_IMPORT_RE)) {
    const resolvedRel = posix.normalize(posix.join(dirname(rel).replace(/\\/g, '/'), m[1]));
    if (!visitedInitialJs.has(resolvedRel)) {
      jsQueue.push(resolvedRel);
    }
  }
}

const FORBIDDEN_INITIAL_JS_SIGNATURES = [
  'react-flow__renderer',
  'react-flow__viewport',
  'react-flow__node',
  'react-flow__edges',
];

const FORBIDDEN_INITIAL_CSS_SIGNATURES = [
  '.react-flow__renderer',
  '.react-flow__viewport',
  '.react-flow__node',
];

for (const rel of visitedInitialJs) {
  const code = readFileSync(resolve(distDir, rel), 'utf8');
  for (const sig of FORBIDDEN_INITIAL_JS_SIGNATURES) {
    if (code.includes(sig)) {
      violations.push(`首屏入口 JS [${rel}] 不得包含 @xyflow/react 特征 "${sig}"`);
    }
  }
}

for (const rel of initialCssFiles) {
  const abs = resolve(distDir, rel);
  if (!existsSync(abs)) continue;
  const css = readFileSync(abs, 'utf8');
  for (const sig of FORBIDDEN_INITIAL_CSS_SIGNATURES) {
    if (css.includes(sig)) {
      violations.push(`首屏入口 CSS [${rel}] 不得包含 @xyflow/react 样式 "${sig}"（须随懒加载画布按需加载）`);
    }
  }
}

// 3. 验证 dist/assets 中同时存在异步懒加载的 @xyflow/react JS 与 CSS chunk
const assetsDir = resolve(distDir, 'assets');
const lazyXyflowJsChunks = [];
const lazyXyflowCssChunks = [];
if (existsSync(assetsDir)) {
  for (const file of readdirSync(assetsDir)) {
    const rel = `assets/${file}`;
    if (file.endsWith('.js') && !visitedInitialJs.has(rel) && !graphInitialChunks.has(rel)) {
      const code = readFileSync(resolve(assetsDir, file), 'utf8');
      if (code.includes('react-flow__renderer') || code.includes('react-flow__viewport')) {
        lazyXyflowJsChunks.push(rel);
      }
    } else if (file.endsWith('.css') && !initialCssFiles.has(rel)) {
      const css = readFileSync(resolve(assetsDir, file), 'utf8');
      if (css.includes('.react-flow__renderer') || css.includes('.react-flow__viewport')) {
        lazyXyflowCssChunks.push(rel);
      }
    }
  }
}

if (lazyXyflowJsChunks.length === 0) {
  violations.push('未检测到按需动态 import() 拆出的 @xyflow/react 异步懒加载 JS chunk');
}
if (lazyXyflowCssChunks.length === 0) {
  violations.push('未检测到按需动态 import() 拆出的 @xyflow/react 异步懒加载 CSS chunk');
}

if (violations.length > 0) {
  console.error(`[FAIL] Vite 首屏分包与 @xyflow/react 懒加载断言失败（ADR-0013）:\n  - ${violations.join('\n  - ')}`);
  process.exit(1);
}

console.log(
  `[OK] 模块图与物理产物双重校验通过：首屏主包（${graphInitialChunks.size} JS / ${initialCssFiles.size} CSS）零 @xyflow/react 与 zustand 污染；异步懒加载 JS=[${lazyXyflowJsChunks.join(', ')}] CSS=[${lazyXyflowCssChunks.join(', ')}]`,
);
