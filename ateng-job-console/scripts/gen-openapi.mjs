/**
 * 从仓库根 OpenAPI 3.1.0 契约生成前端 TypeScript 类型定义，并支持 --check 零漂移校验。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { mkdirSync, readFileSync, writeFileSync, existsSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import openapiTS, { astToString } from 'openapi-typescript';

const consoleRoot = resolve(import.meta.dirname, '..');
const specPath = resolve(consoleRoot, '..', 'docs', 'openapi', 'ateng-job-admin-v1.json');
const outPath = resolve(consoleRoot, 'src', 'api', 'openapi.generated.ts');
const checkOnly = process.argv.includes('--check');

const HEADER = `/**
 * 自动生成文件：源自 docs/openapi/ateng-job-admin-v1.json，请勿手工修改。
 * 更新方式：pnpm --dir ateng-job-console run gen:openapi
 */

`;

const spec = JSON.parse(readFileSync(specPath, 'utf8'));
const ast = await openapiTS(spec);
const generated = (HEADER + astToString(ast)).replace(/\r\n/g, '\n').replace(/\r/g, '\n');
const normalized = generated.endsWith('\n') ? generated : `${generated}\n`;

if (checkOnly) {
  if (!existsSync(outPath)) {
    console.error(`[FAIL] 缺少已生成的 OpenAPI 类型文件: ${outPath}`);
    process.exit(1);
  }
  const current = readFileSync(outPath, 'utf8').replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  if (current !== normalized) {
    console.error('[FAIL] 前端 OpenAPI TypeScript 类型已漂移，请执行 pnpm --dir ateng-job-console run gen:openapi 更新。');
    process.exit(1);
  }
  console.log('[OK] OpenAPI 3.1.0 与前端 TypeScript 类型零漂移校验通过。');
} else {
  mkdirSync(dirname(outPath), { recursive: true });
  writeFileSync(outPath, normalized, 'utf8');
  console.log(`[OK] 已生成 ${outPath} (${Buffer.byteLength(normalized, 'utf8')} bytes)。`);
}
