import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempDisposableSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../../..', import.meta.url));
const options = { cwd: root, windowsHide: true, maxBuffer: 32 * 1024 * 1024 };
const git = (...args) => execFileSync('git', ['--no-optional-locks', ...args], options);
const list = (...args) => git(...args).toString('utf8').split('\0').filter(Boolean);
const run = (command, args, env = process.env) =>
  execFileSync(command, args, { ...options, env, stdio: 'inherit' });

function requireStagedConfig(...paths) {
  const changed = list('ls-files', '--modified', '--others', '-z', '--', ...paths);
  if (changed.length) {
    throw new Error(`检查配置与暂存区不一致，请先处理以下文件：\n${changed.join('\n')}`);
  }
}

const diff = ['diff', '--cached', '--no-ext-diff'];
run('git', [...diff, '--check']);
const files = list(...diff, '--no-renames', '--name-only', '--diff-filter=AMT', '-z');
const modes = new Map(list('ls-files', '--stage', '-z').map((entry) =>
  [entry.slice(entry.indexOf('\t') + 1), entry.slice(0, 6)]));
const decoder = new TextDecoder('utf-8', { fatal: true });
function stagedText(file) {
  if (!['100644', '100755'].includes(modes.get(file))) {
    throw new Error(`暂存源码必须是普通文件：${file}`);
  }
  return decoder.decode(git('show', `:0:${file}`));
}

requireStagedConfig('tools/quality/scripts/lint-docs.mjs', 'tools/quality/pnpm-lock.yaml');
const { isDocument, lintDocs } = await import('./lint-docs.mjs');
// 删除或改名可能使未修改文档中的引用失效。
const deleted = list(...diff, '--no-renames', '--name-only', '--diff-filter=D', '-z');
const tracked = [...modes.keys()];
lintDocs((deleted.length ? tracked : files).filter(isDocument), stagedText, tracked);

const scripts = files.filter((file) => /^tools\/(quality|native)\/.+\.[cm]?js$/i.test(file));
if (scripts.length) {
  const config = 'tools/quality/eslint.config.mjs';
  requireStagedConfig(config);
  const { ESLint } = await import('eslint');
  const lint = new ESLint({ cwd: root, overrideConfigFile: path.join(root, config) });
  const results = [];
  for (const file of scripts) {
    results.push(...await lint.lintText(stagedText(file), { filePath: path.join(root, file) }));
  }
  if (results.some((result) => result.errorCount || result.warningCount)) {
    throw new Error((await lint.loadFormatter('stylish')).format(results));
  }
}

const native = /^app\/src\/main\/cpp\/(?!third_party\/).+\.(?:c|cc|cpp|cxx|h|hh|hpp|hxx)$/i;
if (files.some((file) => native.test(file))) {
  requireStagedConfig('tools/native/check.mjs', 'tools/native/format-baseline.json', '.clang-format');
  run(process.execPath, ['tools/native/check.mjs', '--staged']);
}

const sources = files.filter((file) =>
  /^(?:app|tools\/tinker)\/src\/.+\.(?:kt|java)$/i.test(file)
  || /^(?:(?:app|tools\/tinker|gradle)\/)?[^/]+\.gradle\.kts$/i.test(file));
if (sources.length) {
  requireStagedConfig(
    'build.gradle.kts', 'settings.gradle.kts', 'app/build.gradle.kts', 'gradle.properties',
    'gradle', 'gradlew', 'gradlew.bat', 'config', '.editorconfig', '.gitattributes',
  );
  // 保留相对路径以使用相同的格式基线，任何情况下都不覆盖工作区或暂存区。
  const build = path.join(root, 'build');
  mkdirSync(build, { recursive: true });
  using snapshot = mkdtempDisposableSync(path.join(build, 'staged-'));
  for (const file of ['.editorconfig', ...sources]) {
    const target = path.resolve(snapshot.path, file);
    if (!target.startsWith(snapshot.path + path.sep)) throw new Error(`非法暂存路径：${file}`);
    mkdirSync(path.dirname(target), { recursive: true });
    writeFileSync(target, stagedText(file));
  }
  const env = { ...process.env, ORG_GRADLE_PROJECT_stagedRoot: snapshot.path };
  // 根项目的格式检查无需加载 :app，保证从未配置 Android SDK 的 Git 客户端也能提交。
  const args = [':stagedFormatCheck', '--configure-on-demand'];
  if (process.platform === 'win32') {
    run('cmd.exe', ['/d', '/c', 'gradlew.bat', ...args], env);
  } else {
    run('./gradlew', args, env);
  }
}
