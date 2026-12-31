/**
 * 文档质量静态守门脚本：校验 UTF-8 无 BOM / LF、零本机绝对路径、零真实凭据、
 * 相对链接存在性，并支持 --check-external 模式执行外部 HTTPS 链接可达性巡检。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, extname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const LOCAL_PATH_PATTERNS = [
  /file:\/\/\//i,
  /(?<![A-Za-z0-9_])[A-Za-z]:\\(?:[^\s\\"'`]+\\)+/,
  /\/Users\/[A-Za-z0-9._-]+\//,
];

const SECRET_PATTERNS = [
  { name: 'private-key', regex: /-----BEGIN [A-Z ]*PRIVATE KEY-----/ },
  { name: 'github-token', regex: /\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}\b/ },
  { name: 'aws-access-key', regex: /\bAKIA[0-9A-Z]{16}\b/ },
  { name: 'openai-key', regex: /\bsk-[A-Za-z0-9]{32,}\b/ },
];

const EXTERNAL_SKIP_HOSTS = new Set([
  'localhost',
  '127.0.0.1',
  'example.com',
  'portal.example.com',
  'jobs.example.com',
  'ateng-job.example.com',
  'ateng-job.dev',
]);

function stripFencedCodeBlocks(text) {
  return text.replace(/```[\s\S]*?```/g, (block) => block.replace(/[^\n]/g, ' '));
}

function stripInlineCode(text) {
  return text.replace(/`[^`\n]+`/g, (span) => ' '.repeat(span.length));
}

/**
 * 提取非代码块内的 HTTPS 外部 URL（去重保序）。
 *
 * @param {string} markdown Markdown 文本
 * @returns {string[]} 去重后的 URL 列表
 */
export function extractExternalUrls(markdown) {
  const cleaned = stripInlineCode(stripFencedCodeBlocks(markdown));
  const matches = cleaned.match(/https:\/\/[^\s)>\]"'`，。；！？]+/g) ?? [];
  const seen = new Set();
  const result = [];
  for (const raw of matches) {
    const url = raw.replace(/[.,;:!?)]+$/, '');
    if (!seen.has(url)) {
      seen.add(url);
      result.push(url);
    }
  }
  return result;
}

/**
 * 校验单个文档文件的字节与文本规范（不含跨文件链接）。
 *
 * @param {Buffer} buffer 原始文件字节
 * @param {string} displayPath 用于报错展示的相对路径
 * @returns {Array<{ rule: string, file: string, message: string }>} 问题清单
 */
export function checkFileContent(buffer, displayPath) {
  const issues = [];
  if (buffer.length >= 3 && buffer[0] === 0xef && buffer[1] === 0xbb && buffer[2] === 0xbf) {
    issues.push({ rule: 'no-bom', file: displayPath, message: '检测到 UTF-8 BOM，请转为无 BOM。' });
  }
  const text = buffer.toString('utf8');
  if (text.includes('\r')) {
    issues.push({ rule: 'lf-only', file: displayPath, message: '检测到 CRLF/CR 换行，请统一为 LF。' });
  }
  for (const pattern of LOCAL_PATH_PATTERNS) {
    if (pattern.test(text)) {
      issues.push({ rule: 'no-local-path', file: displayPath, message: `检测到疑似本机绝对路径 (${pattern})。` });
      break;
    }
  }
  for (const secret of SECRET_PATTERNS) {
    if (secret.regex.test(text)) {
      issues.push({ rule: 'no-secret', file: displayPath, message: `检测到疑似真实凭据模式: ${secret.name}。` });
      break;
    }
  }
  const withoutCode = stripInlineCode(stripFencedCodeBlocks(text));
  if (displayPath.endsWith('.md') && /<img\b[^>]*\bsrc=["']\/images\//i.test(withoutCode)) {
    issues.push({
      rule: 'use-withbase-component',
      file: displayPath,
      message: '检测到未走 withBase() 的原始 HTML <img src="/images/...">，请改用 <DocShot /> 或 <DocDiagram />。',
    });
  }
  return issues;
}

function collectMarkdownLinks(markdown) {
  const cleaned = stripInlineCode(stripFencedCodeBlocks(markdown));
  const links = [];
  const re = /!?\[[^\]]*\]\(([^)]+)\)/g;
  let m;
  while ((m = re.exec(cleaned)) !== null) {
    let target = m[1].trim();
    // 去掉可选标题与尖括号包裹
    if (target.startsWith('<') && target.includes('>')) {
      target = target.slice(1, target.indexOf('>'));
    } else {
      target = target.split(/\s+/)[0];
    }
    if (!target || target.startsWith('#') || /^[a-z]+:/i.test(target) || target.startsWith('//')) {
      continue;
    }
    const withoutHash = target.split('#')[0].split('?')[0];
    if (withoutHash) {
      links.push(withoutHash);
    }
  }
  return links;
}

function collectComponentAssetRefs(markdown) {
  const cleaned = stripInlineCode(stripFencedCodeBlocks(markdown));
  const refs = [];
  const tagRe = /<(DocShot|DocDiagram)\b([\s\S]*?)\/?>/g;
  const attrRe = /\b(?:src|dark-src|darkSrc)=["']([^"']+)["']/g;
  let tagMatch;
  while ((tagMatch = tagRe.exec(cleaned)) !== null) {
    const attrs = tagMatch[2];
    let attrMatch;
    while ((attrMatch = attrRe.exec(attrs)) !== null) {
      const target = attrMatch[1].trim().split('#')[0].split('?')[0];
      if (target && !/^[a-z]+:/i.test(target) && !target.startsWith('//')) {
        refs.push(target);
      }
    }
  }
  return refs;
}

function resolveDocTarget(fromFile, target, repoRoot, websiteDocsRoot) {
  if (target.startsWith('/')) {
    if (websiteDocsRoot) {
      const publicPath = resolve(websiteDocsRoot, 'public', target.slice(1));
      const docPath = resolve(websiteDocsRoot, target.slice(1));
      const docMdPath = docPath.endsWith('.md') ? docPath : `${docPath}.md`;
      const docIndexPath = join(docPath, 'index.md');
      const docHtmlMd = target.endsWith('.html')
        ? resolve(websiteDocsRoot, target.slice(1).replace(/\.html$/, '.md'))
        : null;
      return [publicPath, docPath, docMdPath, docIndexPath, docHtmlMd].filter(Boolean).some((p) => existsSync(p));
    }
    return existsSync(resolve(repoRoot, target.slice(1)));
  }
  const base = resolve(dirname(fromFile), target);
  const candidates = [base];
  if (!extname(base)) {
    candidates.push(`${base}.md`, join(base, 'index.md'), join(base, 'README.md'));
  } else if (target.endsWith('.html')) {
    candidates.push(base.replace(/\.html$/, '.md'));
  }
  return candidates.some((c) => existsSync(c));
}

function walkFiles(dir, exts, acc = []) {
  if (!existsSync(dir)) {
    return acc;
  }
  for (const name of readdirSync(dir)) {
    if (name === 'node_modules' || name === 'dist' || name === 'cache' || name === '.git') {
      continue;
    }
    const full = join(dir, name);
    const st = statSync(full);
    if (st.isDirectory()) {
      walkFiles(full, exts, acc);
    } else if (exts.has(extname(name).toLowerCase())) {
      acc.push(full);
    }
  }
  return acc;
}

/**
 * 扫描一组文档文件并聚合规范问题与外部链接清单。
 *
 * @param {string[]} files 文件绝对路径列表
 * @param {{ repoRoot: string, websiteDocsRoot?: string }} options 扫描基准目录
 * @returns {{ issues: Array<{ rule: string, file: string, message: string }>, externalUrls: string[] }}
 */
export function scanPaths(files, { repoRoot, websiteDocsRoot }) {
  const issues = [];
  const urlSet = new Set();

  for (const file of files) {
    const rel = file.replace(repoRoot, '').replace(/^[\\/]+/, '').replace(/\\/g, '/');
    const buf = readFileSync(file);
    issues.push(...checkFileContent(buf, rel));

    if (extname(file).toLowerCase() === '.md') {
      const text = buf.toString('utf8');
      for (const target of collectMarkdownLinks(text)) {
        if (!resolveDocTarget(file, target, repoRoot, websiteDocsRoot)) {
          issues.push({
            rule: 'relative-link-exists',
            file: rel,
            message: `相对链接目标不存在: ${target}`,
          });
        }
      }
      if (websiteDocsRoot) {
        for (const assetTarget of collectComponentAssetRefs(text)) {
          const assetFile = assetTarget.startsWith('/')
            ? resolve(websiteDocsRoot, 'public', assetTarget.slice(1))
            : resolve(dirname(file), assetTarget);
          if (!existsSync(assetFile)) {
            issues.push({
              rule: 'component-asset-exists',
              file: rel,
              message: `图文组件引用的图片资产不存在: ${assetTarget}`,
            });
          }
        }
      }
      for (const url of extractExternalUrls(text)) {
        urlSet.add(url);
      }
    }
  }

  return { issues, externalUrls: [...urlSet].sort() };
}

async function checkExternalUrls(urls) {
  const failures = [];
  const queue = urls.filter((raw) => {
    try {
      const u = new URL(raw);
      // 跳过尚未发布首次 Pages 部署的自站域名与占位域名
      if (EXTERNAL_SKIP_HOSTS.has(u.hostname)) {
        return false;
      }
      if (u.hostname === 'atengk.github.io' && u.pathname.startsWith('/ateng-job')) {
        return false;
      }
      return true;
    } catch {
      failures.push({ url: raw, reason: '非法 URL 格式' });
      return false;
    }
  });

  const concurrency = 6;
  let index = 0;

  async function worker() {
    while (index < queue.length) {
      const url = queue[index++];
      let ok = false;
      let lastStatus = '';
      for (const method of ['HEAD', 'GET']) {
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 10000);
        try {
          const resp = await fetch(url, {
            method,
            redirect: 'follow',
            signal: controller.signal,
            headers: { 'User-Agent': 'ateng-job-doc-checker/1.0' },
          });
          lastStatus = `HTTP ${resp.status}`;
          if (resp.status >= 200 && resp.status < 400) {
            ok = true;
            break;
          }
          // 某些站点拒绝 HEAD 或限流，尝试 GET
          if (resp.status === 405 || resp.status === 403) {
            continue;
          }
        } catch (err) {
          lastStatus = err?.name === 'AbortError' ? 'TIMEOUT' : String(err?.message ?? err);
        } finally {
          clearTimeout(timer);
        }
      }
      if (!ok) {
        failures.push({ url, reason: lastStatus });
      }
    }
  }

  await Promise.all(Array.from({ length: Math.min(concurrency, queue.length) }, () => worker()));
  return { checked: queue.length, failures };
}

async function runCli() {
  const websiteRoot = resolve(import.meta.dirname, '..');
  const repoRoot = resolve(websiteRoot, '..');
  const websiteDocsRoot = resolve(websiteRoot, 'docs');
  const checkExt = process.argv.includes('--check-external');

  const files = [
    ...walkFiles(websiteDocsRoot, new Set(['.md', '.ts', '.mts', '.css', '.vue'])),
    ...walkFiles(resolve(websiteRoot, 'scripts'), new Set(['.mjs', '.md', '.sql'])).filter((f) => !f.endsWith('.test.mjs')),
    ...walkFiles(resolve(websiteRoot, 'assets', 'diagrams'), new Set(['.drawio'])),
    ...walkFiles(resolve(websiteRoot, 'assets', 'charts'), new Set(['.html'])),
    ...walkFiles(resolve(repoRoot, 'docs'), new Set(['.md'])),
    ...walkFiles(resolve(repoRoot, 'benchmarks'), new Set(['.md'])),
    resolve(repoRoot, 'deploy', 'README.md'),
    resolve(repoRoot, 'samples', 'sample-distributed-cluster', 'README.md'),
    resolve(repoRoot, 'samples', 'sample-m3-orchestration', 'README.md'),
    resolve(repoRoot, 'README.md'),
  ].filter((f) => existsSync(f));

  const { issues, externalUrls } = scanPaths(files, { repoRoot, websiteDocsRoot });
  if (issues.length > 0) {
    console.error(`[FAIL] 文档规范校验发现 ${issues.length} 处问题：`);
    for (const issue of issues) {
      console.error(`  - [${issue.rule}] ${issue.file}: ${issue.message}`);
    }
    process.exit(1);
  }
  console.log(`[OK] 已校验 ${files.length} 个文档/配置文件：UTF-8 无 BOM、LF、零本地路径、零真实凭据、相对链接全有效。`);

  if (checkExt) {
    console.log(`[INFO] 正在实测 ${externalUrls.length} 条外部 HTTPS 链接可达性...`);
    const { checked, failures } = await checkExternalUrls(externalUrls);
    if (failures.length > 0) {
      console.error(`[FAIL] 外部链接校验存在 ${failures.length}/${checked} 处失败：`);
      for (const f of failures) {
        console.error(`  - ${f.url} -> ${f.reason}`);
      }
      process.exit(1);
    }
    console.log(`[OK] 全部 ${checked} 条外部链接可达。`);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  await runCli();
}
