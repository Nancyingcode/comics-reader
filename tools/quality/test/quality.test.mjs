import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { copyFileSync, mkdirSync, mkdtempDisposableSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import test from 'node:test';

const quality = path.resolve(import.meta.dirname, '..');
const root = path.resolve(quality, '../..');
const cli = path.join(quality, 'node_modules/@commitlint/cli/cli.js');

test('提交说明允许中文、可选范围、合并与回退信息', () => {
  function check(input, status, expected) {
    const result = spawnSync(process.execPath, [cli, '--config', 'tools/quality/commitlint.config.mjs', '--verbose'], {
      input, cwd: root, encoding: 'utf8', windowsHide: true,
    });
    const output = result.stdout + result.stderr;
    assert.equal(result.status, status, output);
    if (expected) assert.match(output, expected);
  }
  check('feat(reader): 改进 WebDAV 阅读', 0, /0 warnings/);
  check('fix: 修复书库加载', 0);
  check('Merge continuous scrolling', 0);
  check('Revert "previous change"', 0);
  check('fix(other): 修复书库加载', 0, /scope-enum/);
  check('wrong(reader): 错误类型。', 1, /subject-no-cjk-full-stop/);
  check('wrong: description.', 1, /type-enum/);
  check('fix: ' + '字'.repeat(51), 1, /subject-max-length/);
});

function repository(t) {
  // 在工具目录下复用已安装的开发依赖，隔离 Git 传给 hook 的环境，绝不写入调用方索引。
  const build = path.join(quality, 'build');
  mkdirSync(build, { recursive: true });
  const temp = mkdtempDisposableSync(path.join(build, 'test index-'));
  t.after(() => temp.remove());
  const cwd = temp.path;
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^GIT_/i.test(key)));
  const options = { cwd, env, encoding: 'utf8', windowsHide: true };
  const git = (...args) => execFileSync('git', args, options);
  const write = (file, text) => {
    mkdirSync(path.dirname(path.join(cwd, file)), { recursive: true });
    writeFileSync(path.join(cwd, file), text, { mode: 0o755 });
  };
  git('init', '--quiet');
  mkdirSync(path.join(cwd, 'tools/quality/scripts'), { recursive: true });
  for (const file of ['scripts/lint-index.mjs', 'scripts/lint-docs.mjs', 'eslint.config.mjs']) {
    copyFileSync(path.join(quality, file), path.join(cwd, 'tools/quality', file));
  }
  write('.gitattributes', '* text eol=lf\n*.bat text eol=crlf\n');
  git('add', '--', '.');
  function check(expectedError) {
    const result = spawnSync(process.execPath, ['tools/quality/scripts/lint-index.mjs'], options);
    const output = result.stdout + result.stderr;
    if (expectedError) {
      assert.notEqual(result.status, 0, output);
      assert.match(output, expectedError);
    } else {
      assert.equal(result.status, 0, output);
    }
  }
  return { cwd, git, write, check };
}

test('无 HEAD 时校验暂存版本，保留未暂存修改并拒绝规则漂移', (t) => {
  const { cwd, git, write, check } = repository(t);
  const name = 'tools/quality/部分 暂存.mjs';
  const valid = 'export const value = 1;\n';
  const invalid = 'export var value = 1;\n';
  write(name, valid);
  git('add', '--', name);
  write(name, invalid);
  check();
  assert.equal(git('show', ':' + name), valid);
  assert.equal(readFileSync(path.join(cwd, name), 'utf8'), invalid);
  git('add', '--', name);
  write(name, valid);
  check(/no-var/);
  assert.equal(git('show', ':' + name), invalid);
  assert.equal(readFileSync(path.join(cwd, name), 'utf8'), valid);
  write('tools/quality/eslint.config.mjs', 'export default [];\n');
  check(/检查配置与暂存区不一致/);
});

test('本地文档链接目标必须进入索引，代码块内的示例不作为链接', (t) => {
  const { git, write, check } = repository(t);
  write('README.md', '# 文档\n\n[说明](docs/说明.md)\n\n`[示例](missing.md)`\n');
  write('docs/说明.md', '# 说明\n');
  git('add', '--', 'README.md');
  check(/local-links/);
  git('add', '--', 'docs/说明.md');
  check();
});

test('Gradle 收到的快照包含暂存源码与 .editorconfig，检查结束后删除快照', (t) => {
  const { cwd, git, write, check } = repository(t);
  const source = 'app/src/main/java/书架.kt';
  write('.editorconfig', 'root = true\n');
  write(source, 'class Shelf\n');
  write('gradlew', '#!/bin/sh\nnode probe.mjs "$@"\n');
  write('gradlew.bat', '@node probe.mjs %*\r\n');
  write('probe.mjs', `
    import { readFileSync } from 'node:fs';
    import assert from 'node:assert/strict';
    const dir = process.env.ORG_GRADLE_PROJECT_stagedRoot;
    assert.deepEqual(process.argv.slice(2), [':stagedFormatCheck', '--configure-on-demand']);
    assert.equal(readFileSync(dir + '/${source}', 'utf8'), 'class Shelf\\n');
    assert.equal(readFileSync(dir + '/.editorconfig', 'utf8'), 'root = true\\n');
  `.trim() + '\n');
  git('add', '--', '.');
  write(source, 'unstaged');
  check();
  assert.deepEqual(readdirSync(path.join(cwd, 'build')), []);
});
