/**
 * sync-openapi.mjs 单元测试：验证按路径前缀分组生成原生 VitePress OpenAPI 文档页、
 * 逐字节同步原始 JSON 与 --check 零漂移拦截行为。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { buildApiMarkdown, groupOperation, syncOpenApi } from './sync-openapi.mjs';

const SAMPLE_SPEC = {
  openapi: '3.1.0',
  info: {
    title: 'Sample Admin API',
    version: '0.1.0-SNAPSHOT',
    description: '示例契约',
    license: { name: 'Apache-2.0', url: 'https://www.apache.org/licenses/LICENSE-2.0' },
  },
  servers: [{ url: '/ateng-job/api/v1', description: '默认前缀' }],
  'x-permissions': {
    'ateng-job:read': '只读查看',
    'ateng-job:log:read': '读取日志',
  },
  paths: {
    '/bootstrap': {
      get: {
        operationId: 'bootstrap',
        summary: '获取引导配置',
        'x-required-permission': 'authenticated',
        parameters: [{ name: 'X-Tenant-Id', in: 'header', required: false, schema: { type: 'string' } }],
        responses: {
          '200': {
            description: '成功',
            content: { 'application/json': { schema: { $ref: '#/components/schemas/BootstrapResponse' } } },
          },
          '401': {
            description: '未认证',
            content: { 'application/problem+json': { schema: { $ref: '#/components/schemas/ProblemDetail' } } },
          },
        },
      },
    },
    '/workflow-runs/{runId}/resume': {
      post: {
        operationId: 'resumeWorkflowRun',
        summary: '不可变断点续跑',
        'x-required-permission': 'ateng-job:execution:trigger',
        parameters: [{ name: 'runId', in: 'path', required: true, schema: { type: 'string' } }],
        responses: {
          '201': {
            description: '续跑实例已派生',
          },
        },
      },
    },
    '/executions/{id}/logs/stream': {
      get: {
        operationId: 'streamExecutionLogs',
        summary: '实时 SSE 日志流',
        'x-required-permission': 'ateng-job:log:read',
        parameters: [
          { name: 'id', in: 'path', required: true, schema: { type: 'string' } },
          { name: 'Last-Event-ID', in: 'header', required: false, schema: { type: 'string' } },
        ],
        responses: {
          '200': {
            description: '事件流',
            content: { 'text/event-stream': { schema: { type: 'string' } } },
          },
        },
      },
    },
  },
  components: {
    schemas: {
      BootstrapResponse: {
        type: 'object',
        properties: {
          apiPrefix: { type: 'string' },
          version: { type: 'string' },
        },
      },
      ProblemDetail: {
        type: 'object',
        properties: {
          code: { type: 'string' },
          status: { type: 'integer' },
        },
      },
    },
  },
};

test('groupOperation 按路径前缀将无 tag 端点确定性分组', () => {
  assert.equal(groupOperation('/bootstrap'), 'system');
  assert.equal(groupOperation('/overview/metrics'), 'system');
  assert.equal(groupOperation('/handlers'), 'system');
  assert.equal(groupOperation('/definitions'), 'definitions');
  assert.equal(groupOperation('/definitions/{key}/trigger'), 'definitions');
  assert.equal(groupOperation('/definitions/{key}/revisions'), 'definitions');
  assert.equal(groupOperation('/definitions/{key}/revisions/{revisionNo}/rollback'), 'definitions');
  assert.equal(groupOperation('/cron/preview'), 'definitions');
  assert.equal(groupOperation('/calendars'), 'calendars');
  assert.equal(groupOperation('/calendars/import'), 'calendars');
  assert.equal(groupOperation('/executions/{id}/logs/stream'), 'executions');
  assert.equal(groupOperation('/executions/{id}/shards'), 'executions');
  assert.equal(groupOperation('/executions/{id}/resume-failed-shards'), 'executions');
  assert.equal(groupOperation('/logs/search'), 'executions');
  assert.equal(groupOperation('/workflows'), 'workflows');
  assert.equal(groupOperation('/workflows/validate'), 'workflows');
  assert.equal(groupOperation('/workflows/{key}/revisions/{revisionNo}/rollback'), 'workflows');
  assert.equal(groupOperation('/workflow-runs'), 'workflows');
  assert.equal(groupOperation('/workflow-runs/{runId}/resume'), 'workflows');
  assert.equal(groupOperation('/nodes'), 'cluster');
  assert.equal(groupOperation('/openapi.json'), 'openapi');
});

test('buildApiMarkdown 输出包含权限字典、端点详情、占位 Token curl 与下载链接', () => {
  const md = buildApiMarkdown(SAMPLE_SPEC);
  assert.ok(md.includes('<!-- 自动生成文件'));
  assert.ok(md.includes('ateng-job:log:read'));
  assert.ok(md.includes('YOUR_API_TOKEN'));
  assert.ok(md.includes('/ateng-job/api/v1/bootstrap'));
  assert.ok(md.includes('GET /executions/{id}/logs/stream'));
  assert.ok(md.includes('/ateng-job/api/v1/executions/01940000-0000-7000-8000-000000000001/logs/stream'));
  assert.ok(md.includes('/ateng-job/api/v1/workflow-runs/01940000-0000-7000-8000-000000000002/resume'));
  assert.ok(!md.includes('{runId}"'), 'curl 示例中不应残留未替换的 {runId} 占位符');
  assert.ok(md.includes('(/openapi/ateng-job-admin-v1.json){target="_blank"}'));
  assert.ok(md.includes('Last-Event-ID'));
  assert.ok(md.includes('ACCESS_TOKEN'));
  assert.ok(md.includes('POST') && md.includes('/access-tokens/{id}/revoke'));
  assert.ok(md.includes('ACCESS_TOKEN_MANAGE_FORBIDDEN'));
  assert.ok(!md.includes('\r\n'), '必须固定 LF 换行');
});

test('syncOpenApi 写出产物并通过 --check，篡改后 --check 精确失败', () => {
  const dir = mkdtempSync(join(tmpdir(), 'ateng-job-openapi-'));
  try {
    const specPath = join(dir, 'spec.json');
    const outMd = join(dir, 'docs', 'api', 'index.md');
    const outJson = join(dir, 'docs', 'public', 'openapi', 'ateng-job-admin-v1.json');
    const rawJson = JSON.stringify(SAMPLE_SPEC, null, 2) + '\n';
    writeFileSync(specPath, rawJson, 'utf8');

    const checkMissing = syncOpenApi({ specPath, outMdPath: outMd, outJsonPath: outJson, checkOnly: true });
    assert.equal(checkMissing.ok, false);

    const written = syncOpenApi({ specPath, outMdPath: outMd, outJsonPath: outJson, checkOnly: false });
    assert.equal(written.ok, true);
    assert.equal(readFileSync(outJson, 'utf8'), rawJson);

    const checkPass = syncOpenApi({ specPath, outMdPath: outMd, outJsonPath: outJson, checkOnly: true });
    assert.equal(checkPass.ok, true);

    mkdirSync(join(dir, 'docs', 'api'), { recursive: true });
    writeFileSync(outMd, '# 手工篡改\n', 'utf8');
    const checkDrift = syncOpenApi({ specPath, outMdPath: outMd, outJsonPath: outJson, checkOnly: true });
    assert.equal(checkDrift.ok, false);
    assert.match(checkDrift.message, /sync:openapi/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
