import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { homedir } from 'node:os';
import { join, relative, resolve, sep } from 'node:path';

const root = resolve(import.meta.dirname, '../..');
const sourceDir = 'app/src/main/cpp';
const mode = process.argv[2];
if (!['--check', '--report', '--staged'].includes(mode) || process.argv.length !== 3) {
  throw new Error('Usage: node tools/native/check.mjs --check | --report | --staged');
}
const staged = mode === '--staged';
const report = mode === '--report';
const git = (...args) => execFileSync('git', ['--no-optional-locks', ...args], {
  cwd: root, encoding: 'utf8', windowsHide: true,
});
const read = (file) => readFileSync(join(root, file), 'utf8');
const cpp = /\.(?:c|cc|cpp|cxx|h|hh|hpp|hxx)$/i;

function sources(dir) {
  return readdirSync(join(root, dir), { withFileTypes: true }).flatMap((entry) => {
    if (entry.name === 'third_party') return [];
    const path = `${dir}/${entry.name}`;
    if (entry.isDirectory()) return sources(path);
    if (entry.isSymbolicLink()) throw new Error(`Unexpected native symlink: ${path}`);
    return cpp.test(path) ? [path] : [];
  });
}

function tool(name) {
  const { ANDROID_HOME, ANDROID_SDK_ROOT, LOCALAPPDATA } = process.env;
  const sdk = ANDROID_HOME || ANDROID_SDK_ROOT || [
    LOCALAPPDATA && join(LOCALAPPDATA, 'Android/Sdk'), join(homedir(), 'AppData/Local/Android/Sdk'),
    join(homedir(), 'Android/Sdk'), join(homedir(), 'Library/Android/sdk'),
  ].find((dir) => dir && existsSync(dir));
  const host = { win32: 'windows', linux: 'linux', darwin: 'darwin' }[process.platform];
  // 格式诊断与 LLVM 版本有关，升级应用 NDK 时一起复核两份基线。
  const bin = `ndk/27.1.12297006/toolchains/llvm/prebuilt/${host}-x86_64/bin`;
  const path = sdk && join(sdk, bin, name + (process.platform === 'win32' ? '.exe' : ''));
  if (!path || !existsSync(path)) throw new Error(`Set ANDROID_HOME to an SDK containing ${bin}/${name}`);
  return path;
}

function run(name, args, input) {
  const result = spawnSync(tool(name), args, {
    cwd: root, encoding: 'utf8', windowsHide: true, input, maxBuffer: 16 * 1024 * 1024,
  });
  if (result.error) throw result.error;
  const output = result.stdout + '\n' + result.stderr;
  if (result.status !== 0 || /^Skipping .+ because /m.test(output)) {
    throw new Error(`${name} failed (${result.status}):\n${output}`);
  }
  return output;
}

const matched = new Set();

function check(output, baseline, code) {
  const remaining = structuredClone(baseline);
  let count = 0;
  for (const diagnostic of output.split(/\r?\n/)) {
    if (!diagnostic.includes(': warning:')) continue;
    const match = diagnostic.match(/^(.+?):(\d+):(\d+): warning: .* \[([^\]]+)\]$/);
    if (!match) throw new Error(`Unexpected clang warning: ${diagnostic}`);
    const [, path, line, column, rule] = match;
    const file = relative(root, resolve(root, path)).split(sep).join('/');
    if (!code.has(file)) throw new Error(diagnostic);
    // 按原行内容和列抵扣一次，避免同文件内新问题与已修复的问题相互抵消。
    const key = `${rule}:${column}:${code.get(file)[line - 1]}`;
    const index = remaining[file]?.indexOf(key) ?? -1;
    if (index >= 0) {
      remaining[file][index] = null;
      matched.add(`${file}:${key}:${index}`);
    } else if (!report) {
      process.exitCode = 1;
      console.error(diagnostic);
    }
    if (report) console.log(`${diagnostic}\n  ${JSON.stringify(key)}`);
    count++;
  }
  return count;
}

function rejectStale(baseline) {
  for (const [file, entries] of Object.entries(baseline)) {
    entries.forEach((key, index) => {
      if (matched.has(`${file}:${key}:${index}`)) return;
      console.error(`Remove obsolete baseline entry in ${file}: ${key}`);
      if (!report) process.exitCode = 1;
    });
  }
}

const files = staged
  ? git('diff', '--cached', '--no-ext-diff', '--no-renames', '--name-only', '-z', '--diff-filter=AMT', '--', sourceDir)
    .split('\0').filter((file) => cpp.test(file) && !file.includes('/third_party/'))
  : sources(sourceDir);
const code = new Map();
const format = JSON.parse(read('tools/native/format-baseline.json'));
let formats = 0;
for (const file of files) {
  if (staged && !/^100(?:644|755) /.test(git('ls-files', '--stage', '--', file))) {
    throw new Error(`Cannot check a non-regular source file: ${file}`);
  }
  const input = (staged ? git('show', `:0:${file}`) : read(file)).replaceAll('\r\n', '\n');
  code.set(file, input.split('\n'));
  const args = ['--dry-run', '--style=file:.clang-format', `--assume-filename=${file}`];
  formats += check(run('clang-format', args, input), format, code);
}
console.log(`clang-format: ${files.length} files, ${formats} diagnostics.`);

if (!staged) {
  const tidy = JSON.parse(read('tools/native/tidy-baseline.json'));
  // 两个 32 位 ABI 只加载桩代码。必须同时验证启用 ncnn 的 64 位分支。
  const analyzed = new Set();
  for (const abi of ['arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64']) {
    const dir = `app/.cxx/tools/debug/${abi}`;
    if (!existsSync(join(root, dir, 'compile_commands.json'))) {
      throw new Error(`Missing ${abi} compile database. Run :app:externalNativeBuildDebug first.`);
    }
    const units = JSON.parse(read(`${dir}/compile_commands.json`))
      .map(({ directory, file }) => relative(root, resolve(directory, file)).split(sep).join('/'))
      .filter((file) => code.has(file));
    if (!units.length) throw new Error(`No project translation units in ${dir}`);
    for (const file of units) analyzed.add(file);
    const args = ['--config-file=.clang-tidy', '--quiet', '--use-color=false', '-p', dir, ...units];
    const warnings = check(run('clang-tidy', args), tidy, code);
    console.log(`clang-tidy (${abi}): ${units.length} units, ${warnings} diagnostics.`);
  }
  for (const file of files) {
    if (/\.(c|cc|cpp|cxx)$/i.test(file) && !analyzed.has(file)) throw new Error(`Not compiled by CMake: ${file}`);
  }
  // 只在所有 ABI 都检查后收紧豁免，避免对未编入 32 位目标的逻辑误报。
  rejectStale(format);
  rejectStale(tidy);
}
