/**
 * 从仓库根 OpenAPI 3.1.0 契约自动生成可全文检索的原生 VitePress 接口参考页，
 * 同步原始 JSON 至 website/docs/public/openapi/，并支持 --check 零漂移校验。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const GROUP_META = [
  { id: 'system', title: '系统引导与运行大盘', description: '运行时引导配置（含能力发现标志）、大盘聚合 KPI/趋势桶与在线节点处理器清单。' },
  { id: 'definitions', title: '任务定义与 Cron 预演', description: 'JobDefinition 全套 CRUD（乐观锁）、批量启停、手动触发、变更审计回滚、入参 JSON Schema 与 6 位 Cron 时区/排除日历预演。' },
  { id: 'calendars', title: '业务排除日历（ExclusionCalendar）', description: '排除日历 CRUD、租户与 global 公共域复用以及年度节假日批量 JSON 导入导出。' },
  { id: 'executions', title: '执行历史、动态分片与实时/全局日志', description: '多维精确时间窗执行检索、协作式取消、广播子执行与动态分片查询、失败分片不可变续跑、人工重跑、原生鉴权 SSE 日志流及跨执行全文检索。' },
  { id: 'workflows', title: '工作流 DAG 编排、修订审计与断点续跑', description: 'WorkflowDefinition 乐观锁 CRUD、Kahn 拓扑与条件引擎预校验、WorkflowRevision 审计回滚，以及 WorkflowRun 触发、取消与不可变断点续跑。' },
  { id: 'cluster', title: '集群节点观测', description: '集群 WorkerNode 心跳存活、接入模式（DIRECT_JDBC / HTTP_PULL）、角色掩码与实时并发槽位容量。' },
  { id: 'openapi', title: '契约导出', description: '运行时导出 OpenAPI 3.1.0 JSON 文档（零 springdoc 依赖）。' },
];

const METHOD_ORDER = ['get', 'post', 'put', 'patch', 'delete'];

/**
 * 根据路径前缀将无 tag 的控制面端点确定性归类。
 *
 * @param {string} apiPath OpenAPI path 键
 * @returns {string} 分组 ID
 */
export function groupOperation(apiPath) {
  if (apiPath === '/bootstrap' || apiPath.startsWith('/overview/') || apiPath === '/handlers') {
    return 'system';
  }
  if (apiPath.startsWith('/definitions') || apiPath === '/cron/preview') {
    return 'definitions';
  }
  if (apiPath.startsWith('/calendars')) {
    return 'calendars';
  }
  if (apiPath.startsWith('/executions') || apiPath === '/logs/search') {
    return 'executions';
  }
  if (apiPath.startsWith('/workflows') || apiPath.startsWith('/workflow-runs')) {
    return 'workflows';
  }
  if (apiPath.startsWith('/nodes')) {
    return 'cluster';
  }
  return 'openapi';
}

function normalizeLf(text) {
  const unified = text.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  return unified.endsWith('\n') ? unified : `${unified}\n`;
}

function escapeCell(value) {
  return String(value ?? '-')
    .replace(/\|/g, '\\|')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/\n/g, ' ')
    .trim();
}

function resolveRefName(ref) {
  if (!ref || typeof ref !== 'string') {
    return null;
  }
  const idx = ref.lastIndexOf('/');
  return idx >= 0 ? ref.slice(idx + 1) : ref;
}

function formatSchemaType(schema) {
  if (!schema || typeof schema !== 'object') {
    return 'any';
  }
  if (schema.$ref) {
    const name = resolveRefName(schema.$ref);
    return `[${name}](#schema-${name.toLowerCase()})`;
  }
  if (Array.isArray(schema.type)) {
    return schema.type.join(' \\| ');
  }
  if (schema.type === 'array') {
    const itemDesc = schema.items ? formatSchemaType(schema.items) : 'any';
    return `array&lt;${itemDesc}&gt;`;
  }
  if (Array.isArray(schema.enum)) {
    return `${schema.type ?? 'string'}（\`${schema.enum.join('` / `')}\`）`;
  }
  return schema.format ? `${schema.type}(${schema.format})` : (schema.type ?? 'object');
}

function buildCurlExample(serverUrl, method, apiPath, operation) {
  const upper = method.toUpperCase();
  const samplePath = apiPath
    .replace('{key}', 'daily-report')
    .replace('{revisionNo}', '1')
    .replace('{runId}', '01940000-0000-7000-8000-000000000002')
    .replace('{id}', '01940000-0000-7000-8000-000000000001');
  const lines = [];
  const isSse = apiPath.endsWith('/logs/stream');
  lines.push(isSse ? `curl -N \\` : `curl -X ${upper} \\`);
  if (isSse) {
    lines.push(`  -H "Accept: text/event-stream" \\`);
    lines.push(`  -H "Last-Event-ID: 1:0" \\`);
  }
  lines.push(`  -H "Authorization: Bearer YOUR_API_TOKEN" \\`);
  lines.push(`  -H "X-Tenant-Id: default" \\`);
  if (operation.requestBody) {
    lines.push(`  -H "Content-Type: application/json" \\`);
    lines.push(`  -d '{}' \\`);
  }
  lines.push(`  "http://localhost:8080${serverUrl}${samplePath}"`);
  return lines.join('\n');
}

/**
 * 将 OpenAPI 3.1.0 契约对象确定性渲染为原生 VitePress Markdown 文档。
 *
 * @param {object} spec 解析后的 OpenAPI JSON 对象
 * @returns {string} UTF-8 LF Markdown 文本
 */
export function buildApiMarkdown(spec, downloadHref = '/openapi/ateng-job-admin-v1.json') {
  const serverUrl = spec.servers?.[0]?.url ?? '/ateng-job/api/v1';
  const permissions = spec['x-permissions'] ?? {};
  const schemas = spec.components?.schemas ?? {};

  const groups = new Map(GROUP_META.map((g) => [g.id, []]));
  const allEntries = [];

  for (const apiPath of Object.keys(spec.paths ?? {}).sort()) {
    const pathItem = spec.paths[apiPath] ?? {};
    for (const method of Object.keys(pathItem).sort((a, b) => METHOD_ORDER.indexOf(a) - METHOD_ORDER.indexOf(b))) {
      const op = pathItem[method];
      const groupId = groupOperation(apiPath);
      const entry = { method, apiPath, op, groupId };
      if (!groups.has(groupId)) {
        groups.set(groupId, []);
      }
      groups.get(groupId).push(entry);
      allEntries.push(entry);
    }
  }

  const out = [];
  out.push('<!-- 自动生成文件：源自 docs/openapi/ateng-job-admin-v1.json，请勿手工修改。更新命令：pnpm --dir website run sync:openapi -->');
  out.push('');
  out.push('# 控制面 REST / SSE API 契约（OpenAPI 3.1.0）');
  out.push('');
  out.push(`> **场景痛点**：外部运维平台、CI 流水线或自研宿主前端需要调用 AtengJob 控制面接口时，最怕手写文档与后端控制器漂移。本页在每次构建与 CI 中由 [\`docs/openapi/ateng-job-admin-v1.json\`](https://github.com/atengk/ateng-job/blob/main/docs/openapi/ateng-job-admin-v1.json) 自动同步生成，并支持全站中文检索。`);
  out.push('');
  out.push(`- **契约标题**：${spec.info?.title ?? 'ateng-job Admin Control Plane API'}`);
  out.push(`- **当前版本**：\`${spec.info?.version ?? '1.2.0-SNAPSHOT'}\`（OpenAPI \`${spec.openapi ?? '3.1.0'}\`）`);
  out.push(`- **默认服务前缀**：\`${serverUrl}\`（部署于非根 \`server.servlet.context-path\` 时自动拼接前缀）`);
  out.push(`- **原始契约下载**：[ateng-job-admin-v1.json](${downloadHref}){target="_blank"}（运行时端点：\`${serverUrl}/openapi.json\`）`);
  out.push('- **错误体规范**：全部非 2xx 错误统一返回 RFC 9457 `application/problem+json`（详见 [错误码与 FAQ](../reference/error-codes-and-faq.md)）');
  out.push('');

  out.push('## 鉴权、租户头与 6 项权限原子');
  out.push('');
  out.push('| 请求头 | 用途 | 说明 |');
  out.push('| :--- | :--- | :--- |');
  out.push('| `Authorization: Bearer YOUR_API_TOKEN` | 身份认证 | 嵌入式委派宿主鉴权 SPI；独立 `ateng-job-server` 支持 `NONE` / `STATIC_TOKEN` / `ACCESS_TOKEN` / `TRUSTED_HEADER` / `TRUSTED_HEADER_OR_ACCESS_TOKEN` |');
  out.push('| `X-Tenant-Id: tenant-a` | 多租户作用域 | 未注册 `TenantScopeResolver` 时默认 `default`；持 `ateng-job:tenant:admin` 可切换并管理 `global` |');
  out.push('| `X-Forwarded-Prefix: /gw` | 反向代理前缀 | `/bootstrap` 据此动态计算 `apiPrefix` 与 `basePath`，避免硬编码路径 |');
  out.push('');
  out.push('| 权限原子 | 业务含义 |');
  out.push('| :--- | :--- |');
  for (const [code, desc] of Object.entries(permissions)) {
    out.push(`| \`${code}\` | ${escapeCell(desc)} |`);
  }
  out.push('');

  out.push(`## 全量端点速查（共 ${allEntries.length} 个）`);
  out.push('');
  out.push('| 方法 | 路径 | 所需权限 | 说明 |');
  out.push('| :--- | :--- | :--- | :--- |');
  for (const entry of allEntries) {
    const perm = entry.op['x-required-permission'] ?? '-';
    const anchor = `${entry.method}-${entry.op.operationId ?? entry.apiPath}`.toLowerCase().replace(/[^a-z0-9-]/g, '-');
    out.push(`| \`${entry.method.toUpperCase()}\` | [\`${entry.apiPath}\`](#${anchor}) | \`${perm}\` | ${escapeCell(entry.op.summary)} |`);
  }
  out.push('');

  for (const meta of GROUP_META) {
    const entries = groups.get(meta.id) ?? [];
    if (entries.length === 0) {
      continue;
    }
    out.push(`## ${meta.title}`);
    out.push('');
    out.push(meta.description);
    out.push('');

    for (const entry of entries) {
      const { method, apiPath, op } = entry;
      const anchor = `${method}-${op.operationId ?? apiPath}`.toLowerCase().replace(/[^a-z0-9-]/g, '-');
      const perm = op['x-required-permission'] ?? '-';
      out.push(`### \`${method.toUpperCase()} ${apiPath}\` {#${anchor}}`);
      out.push('');
      out.push(`**${op.summary ?? op.operationId}** · 所需权限：\`${perm}\` · Operation ID：\`${op.operationId ?? '-'}\``);
      out.push('');
      if (op.description) {
        out.push(op.description);
        out.push('');
      }

      if (Array.isArray(op.parameters) && op.parameters.length > 0) {
        out.push('**请求参数**');
        out.push('');
        out.push('| 名称 | 位置 | 必填 | 类型 | 说明 |');
        out.push('| :--- | :--- | :---: | :--- | :--- |');
        for (const p of op.parameters) {
          out.push(
            `| \`${p.name}\` | \`${p.in}\` | ${p.required ? '是' : '否'} | ${formatSchemaType(p.schema)} | ${escapeCell(p.description ?? '-')} |`,
          );
        }
        out.push('');
      }

      if (op.requestBody?.content) {
        out.push('**请求体**');
        out.push('');
        for (const [ct, media] of Object.entries(op.requestBody.content)) {
          out.push(`- \`${ct}\`：${formatSchemaType(media.schema)}${op.requestBody.required ? '（必填）' : '（可选）'}`);
        }
        out.push('');
      }

      if (op.responses && Object.keys(op.responses).length > 0) {
        out.push('**响应状态**');
        out.push('');
        out.push('| 状态码 | 说明 | Content-Type / Schema |');
        out.push('| :---: | :--- | :--- |');
        for (const status of Object.keys(op.responses).sort()) {
          const resp = op.responses[status];
          const contents = resp.content
            ? Object.entries(resp.content)
              .map(([ct, m]) => `\`${ct}\` → ${formatSchemaType(m.schema)}`)
              .join('；')
            : '-';
          out.push(`| \`${status}\` | ${escapeCell(resp.description ?? '-')} | ${contents} |`);
        }
        out.push('');
      }

      out.push('```bash');
      out.push(buildCurlExample(serverUrl, method, apiPath, op));
      out.push('```');
      out.push('');
    }
  }

  const schemaNames = Object.keys(schemas).sort();
  if (schemaNames.length > 0) {
    out.push('## 核心数据模型（Components / Schemas）');
    out.push('');
    out.push('以下 Schema 均由后端 `VictoolsJobSchemaGenerator`（JSON Schema Draft 2020-12）自动导出，与运行时控制面逐字段一致。');
    out.push('');
    for (const name of schemaNames) {
      const schema = schemas[name] ?? {};
      const requiredSet = new Set(Array.isArray(schema.required) ? schema.required : []);
      out.push(`### ${name} {#schema-${name.toLowerCase()}}`);
      out.push('');
      const props = schema.properties ?? {};
      const propNames = Object.keys(props).sort();
      if (propNames.length === 0) {
        out.push(`类型：${formatSchemaType(schema)}`);
        out.push('');
        continue;
      }
      out.push('| 字段 | 类型 | 必填 | 说明 |');
      out.push('| :--- | :--- | :---: | :--- |');
      for (const pn of propNames) {
        const ps = props[pn] ?? {};
        out.push(`| \`${pn}\` | ${formatSchemaType(ps)} | ${requiredSet.has(pn) ? '是' : '否'} | ${escapeCell(ps.description ?? '-')} |`);
      }
      out.push('');
    }
  }

  out.push('## 独立服务端 `ACCESS_TOKEN` 专属端点（5 个） {#server-access-token-endpoints}');
  out.push('');
  out.push('> **物理隔离边界（ADR-0014）**：以下 5 个端点物理隔离于独立服务端 `ateng-job-server`（依赖专属单表 `ateng_job_access_token` / `SERVER_AUTH_V001`），仅在 `ATENG_JOB_SERVER_AUTH_MODE=ACCESS_TOKEN` 且 `ateng.job.console.enabled=true` 时挂载，**不纳入上方通用 55 端点 OpenAPI 契约**。嵌入式 `ateng-job-spring-boot-starter` 及独立态其余模式调用均返回 `404`。');
  out.push('');
  out.push('- **前置鉴权**：调用方必须使用环境变量引导根令牌（`ATENG_JOB_SERVER_STATIC_TOKEN`）或 `canManageTokens=true` 的全局全权托管令牌；普通托管令牌调用返回 `403 ACCESS_TOKEN_MANAGE_FORBIDDEN`。');
  out.push('- **操作护栏**：禁止对引导根令牌执行改/删/吊销（`403 BOOTSTRAP_ROOT_PROTECTED`）；非根管理员禁止吊销当前会话令牌（`403 SELF_REVOKE_FORBIDDEN`）或锁定自身管理权（`403 SELF_MANAGEMENT_LOCKED`）；`principalId` 创建后不可变（`400 PRINCIPAL_ID_IMMUTABLE`）。');
  out.push('');
  out.push('| 方法 | 路径 | 关键参数 / 请求体 | 响应与语义 |');
  out.push('| :--- | :--- | :--- | :--- |');
  out.push('| `GET` | `/access-tokens` | Query：`status`（`ACTIVE`/`EXPIRED`/`REVOKED`）、`keyword`、`page`（默认 `1`）、`size`（默认 `20`） | `200` 分页返回托管令牌列表、引导根令牌元信息及 `currentIsBootstrapRoot` / `currentTokenId`（绝不返回哈希或明文） |');
  out.push('| `GET` | `/access-tokens/{id}` | Path：`id`（UUIDv7） | `200` 返回单条托管令牌元数据与审计字段；不存在返回 `404 NOT_FOUND` |');
  out.push('| `POST` | `/access-tokens` | JSON：`principalId`、`displayName`、`permissions`（6 项权限子集）、`allowedWorkerGroups`、`canManageTokens`、`expiresAt`、`description` | `201` 签发并返回**唯一一次可见**的 `plainTextToken`（`ajk_` 前缀 256-bit 高熵串），库表仅落盘 `token_prefix` 与 `UNIQUE(token_hash)` SHA-256 哈希 |');
  out.push('| `PUT` | `/access-tokens/{id}` | Path：`id`；JSON：`displayName`、`permissions`、`allowedWorkerGroups`、`canManageTokens`、`expiresAt`、`description` | `200` 在线调整元数据与权限/有效期（不改变 `principalId` 与密钥值）；已吊销令牌返回 `409 ACCESS_TOKEN_REVOKED` |');
  out.push('| `POST` | `/access-tokens/{id}/revoke` | Path：`id` | `200` 永久吊销托管令牌（多副本 0 秒全局生效，保留 `revokedAt` / `revokedBy` 审计留痕） |');
  out.push('');
  out.push('```bash');
  out.push('# 签发限定 demo 工作组的只读体验令牌（引导根令牌或令牌管理员调用）');
  out.push(`curl -X POST \\`);
  out.push(`  -H "Authorization: Bearer YOUR_BOOTSTRAP_ROOT_TOKEN_MIN_32_CHARS" \\`);
  out.push(`  -H "Content-Type: application/json" \\`);
  out.push(`  -d '{"principalId":"demo-viewer","displayName":"公网只读体验凭据","permissions":["ateng-job:read","ateng-job:log:read"],"allowedWorkerGroups":["demo"],"canManageTokens":false}' \\`);
  out.push(`  "http://localhost:8080${serverUrl}/access-tokens"`);
  out.push('```');
  out.push('');
  out.push('完整五态轻鉴权部署步骤与 `SERVER_AUTH_V001` 导出命令见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)，10 项专属 RFC 9457 错误码见 [错误码与 FAQ](../reference/error-codes-and-faq.md)。');
  out.push('');

  return normalizeLf(out.join('\n'));
}

/**
 * 同步或校验 OpenAPI 文档产物。
 *
 * @param {object} options 路径与模式
 * @returns {{ ok: boolean, message: string }} 校验/写入结果
 */
export function syncOpenApi({ specPath, outMdPath, outJsonPath, checkOnly = false }) {
  if (!existsSync(specPath)) {
    return { ok: false, message: `[FAIL] 未找到源 OpenAPI 契约文件: ${specPath}` };
  }
  const rawJson = normalizeLf(readFileSync(specPath, 'utf8'));
  const spec = JSON.parse(rawJson);
  const renderedMd = buildApiMarkdown(spec, '/openapi/ateng-job-admin-v1.json');

  if (checkOnly) {
    if (!existsSync(outJsonPath) || !existsSync(outMdPath)) {
      return {
        ok: false,
        message: '[FAIL] 缺少同步产物，请执行 pnpm --dir website run sync:openapi 生成。',
      };
    }
    const currentJson = normalizeLf(readFileSync(outJsonPath, 'utf8'));
    const currentMd = normalizeLf(readFileSync(outMdPath, 'utf8'));
    if (currentJson !== rawJson || currentMd !== renderedMd) {
      return {
        ok: false,
        message: '[FAIL] 官网 OpenAPI 文档页或 JSON 副本已漂移，请执行 pnpm --dir website run sync:openapi 更新。',
      };
    }
    return { ok: true, message: '[OK] 官网 OpenAPI 3.1.0 文档页与 JSON 副本零漂移校验通过。' };
  }

  mkdirSync(dirname(outMdPath), { recursive: true });
  mkdirSync(dirname(outJsonPath), { recursive: true });
  writeFileSync(outMdPath, renderedMd, 'utf8');
  writeFileSync(outJsonPath, rawJson, 'utf8');
  return {
    ok: true,
    message: `[OK] 已同步 OpenAPI 文档页 (${Buffer.byteLength(renderedMd, 'utf8')} bytes) 与 JSON 副本。`,
  };
}

function runCli() {
  const websiteRoot = resolve(import.meta.dirname, '..');
  const specPath = resolve(websiteRoot, '..', 'docs', 'openapi', 'ateng-job-admin-v1.json');
  const outMdPath = resolve(websiteRoot, 'docs', 'api', 'index.md');
  const outJsonPath = resolve(websiteRoot, 'docs', 'public', 'openapi', 'ateng-job-admin-v1.json');
  const checkOnly = process.argv.includes('--check');
  const res = syncOpenApi({ specPath, outMdPath, outJsonPath, checkOnly });
  if (res.ok) {
    console.log(res.message);
  } else {
    console.error(res.message);
    process.exit(1);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  runCli();
}
