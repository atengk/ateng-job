/**
 * Playwright E2E 启动夹具：组装含真实 -Pbuild-ui 静态资源的 classpath 并拉起 ConsoleE2eServerMain。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { spawn, spawnSync } from 'node:child_process';
import { existsSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { delimiter, join, resolve } from 'node:path';

const consoleRoot = resolve(import.meta.dirname, '..');
const repoRoot = resolve(consoleRoot, '..');
const port = process.env.E2E_PORT ?? '18088';
const isWindows = process.platform === 'win32';
const mvnw = isWindows ? join(repoRoot, 'mvnw.cmd') : join(repoRoot, 'mvnw');
const javaExe = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, 'bin', isWindows ? 'java.exe' : 'java')
  : 'java';

const cpFile = join(tmpdir(), `ateng-job-e2e-cp-${process.pid}.txt`);

const uiIndex = join(repoRoot, 'ateng-job-ui', 'target', 'classes', 'META-INF', 'resources', 'ateng-job', 'index.html');
if (!existsSync(uiIndex)) {
  console.error(`[FAIL] 未检测到已联编的单 Jar SPA 资源: ${uiIndex}`);
  console.error('请先执行: ./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-spring-boot-starter -am test-compile');
  process.exit(1);
}

const cpResult = spawnSync(
  mvnw,
  [
    '-B',
    '-q',
    '-pl',
    'ateng-job-spring-boot-starter',
    '-am',
    'test-compile',
    'dependency:build-classpath',
    '-DincludeScope=test',
    '-DexcludeGroupIds=io.github.atengk',
    `-Dmdep.outputFile=${cpFile}`,
  ],
  {
    cwd: repoRoot,
    stdio: 'inherit',
    shell: isWindows,
  },
);

if (cpResult.status !== 0) {
  rmSync(cpFile, { force: true });
  console.error('[FAIL] 生成 E2E 测试 classpath 失败。');
  process.exit(cpResult.status ?? 1);
}

const depsCp = readFileSync(cpFile, 'utf8').trim();
rmSync(cpFile, { force: true });

const moduleOutputs = [
  join(repoRoot, 'ateng-job-core', 'target', 'classes'),
  join(repoRoot, 'ateng-job-storage-jdbc', 'target', 'classes'),
  join(repoRoot, 'ateng-job-engine', 'target', 'classes'),
  join(repoRoot, 'ateng-job-admin-api', 'target', 'classes'),
  join(repoRoot, 'ateng-job-ui', 'target', 'classes'),
  join(repoRoot, 'ateng-job-spring-boot-starter', 'target', 'classes'),
  join(repoRoot, 'ateng-job-spring-boot-starter', 'target', 'test-classes'),
];

const fullCp = [...moduleOutputs, depsCp].filter(Boolean).join(delimiter);

const child = spawn(
  javaExe,
  [
    `-De2e.port=${port}`,
    '-Dateng.job.log.mirror-to-slf4j=false',
    '-cp',
    fullCp,
    'io.github.atengk.job.e2e.ConsoleE2eServerMain',
  ],
  {
    cwd: repoRoot,
    stdio: 'inherit',
  },
);

const shutdown = (signal) => {
  if (!child.killed) {
    child.kill(signal);
  }
};

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('exit', () => shutdown('SIGTERM'));

child.on('exit', (code) => {
  process.exit(code ?? 0);
});
