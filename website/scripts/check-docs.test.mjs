/**
 * check-docs.mjs 单元测试：验证 UTF-8 无 BOM / LF、零本地路径、零真实凭据、
 * 相对链接存在性与外部链接协议合法性校验。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { checkFileContent, extractExternalUrls, scanPaths } from './check-docs.mjs';

test('checkFileContent 放行合法中文 Markdown 与占位符凭据', () => {
  const valid = [
    '# 快速开始',
    '',
    '请配置 `ATENG_JOB_SERVER_STATIC_TOKEN=YOUR_STRONG_STATIC_TOKEN_MIN_32_CHARS` 与 `${API_KEY}`。',
    '详见 [核心概念](./concepts.md) 或 [GitHub](https://github.com/atengk/ateng-job)。',
    '',
  ].join('\n');
  const issues = checkFileContent(Buffer.from(valid, 'utf8'), 'website/docs/guide/quickstart.md');
  assert.deepEqual(issues, []);
});

test('checkFileContent 精准拦截 BOM、CRLF、本地路径与真实私钥头', () => {
  const badBuf = Buffer.from(
    '\uFEFF# 标题\r\n参见 file:///C:/secret/a.md 与 d:\\My\\dev\\ateng-job\\x.md\r\n-----BEGIN RSA PRIVATE KEY-----\r\n',
    'utf8',
  );
  const issues = checkFileContent(badBuf, 'website/docs/bad.md');
  const codes = issues.map((i) => i.rule);
  assert.ok(codes.includes('no-bom'));
  assert.ok(codes.includes('lf-only'));
  assert.ok(codes.includes('no-local-path'));
  assert.ok(codes.includes('no-secret'));
});

test('checkFileContent 忽略代码块内合法示例 URL，但仍检测死链接与 HTTP 不安全明文外部文档', () => {
  const dir = mkdtempSync(join(tmpdir(), 'ateng-job-docs-check-'));
  try {
    mkdirSync(join(dir, 'guide'), { recursive: true });
    writeFileSync(join(dir, 'guide', 'exists.md'), '# 存在\n', 'utf8');
    writeFileSync(
      join(dir, 'guide', 'index.md'),
      [
        '# 索引',
        '[正常](./exists.md)',
        '[坏链](./missing.md)',
        '```bash',
        'curl http://localhost:8080/demo',
        '```',
        '[官方](https://github.com/atengk/ateng-job)',
        '',
      ].join('\n'),
      'utf8',
    );
    const result = scanPaths([join(dir, 'guide', 'index.md')], { repoRoot: dir });
    assert.equal(result.issues.length, 1);
    assert.equal(result.issues[0].rule, 'relative-link-exists');
    assert.match(result.issues[0].message, /missing\.md/);

    const urls = extractExternalUrls(
      '[A](https://github.com/atengk/ateng-job) 与 https://vitepress.dev/zh/ `https://ignored-in-code.example`',
    );
    assert.deepEqual(urls, ['https://github.com/atengk/ateng-job', 'https://vitepress.dev/zh/']);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('checkFileContent 拦截未走 withBase 的原始 HTML <img src="/images/...">', () => {
  const md = '# 图片\n\n<img src="/images/screenshots/overview-light.png" alt="demo" />\n';
  const issues = checkFileContent(Buffer.from(md, 'utf8'), 'website/docs/demo.md');
  assert.ok(issues.some((i) => i.rule === 'use-withbase-component'));
});

test('scanPaths 校验 <DocShot> 与 <DocDiagram> 的 src / dark-src 图片资产存在性', () => {
  const dir = mkdtempSync(join(tmpdir(), 'ateng-job-component-assets-'));
  try {
    const docsRoot = join(dir, 'website', 'docs');
    mkdirSync(join(docsRoot, 'guide'), { recursive: true });
    mkdirSync(join(docsRoot, 'public', 'images', 'screenshots'), { recursive: true });
    mkdirSync(join(docsRoot, 'public', 'images', 'diagrams'), { recursive: true });
    writeFileSync(join(docsRoot, 'public', 'images', 'screenshots', 'ok-light.png'), 'png', 'utf8');
    writeFileSync(join(docsRoot, 'public', 'images', 'diagrams', 'ok.svg'), '<svg/>', 'utf8');

    const mdPath = join(docsRoot, 'guide', 'visuals.md');
    writeFileSync(
      mdPath,
      [
        '# 图文校验',
        '<DocShot src="/images/screenshots/ok-light.png" dark-src="/images/screenshots/missing-dark.png" alt="a" />',
        '<DocDiagram src="/images/diagrams/ok.svg" alt="b" />',
        '<DocDiagram src="/images/diagrams/missing.svg" alt="c" />',
        '```vue',
        '<DocShot src="/images/screenshots/ignored-in-code.png" alt="ignored" />',
        '```',
        '',
      ].join('\n'),
      'utf8',
    );

    const result = scanPaths([mdPath], { repoRoot: dir, websiteDocsRoot: docsRoot });
    const assetIssues = result.issues.filter((i) => i.rule === 'component-asset-exists');
    assert.equal(assetIssues.length, 2);
    assert.ok(assetIssues.some((i) => i.message.includes('/images/screenshots/missing-dark.png')));
    assert.ok(assetIssues.some((i) => i.message.includes('/images/diagrams/missing.svg')));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
