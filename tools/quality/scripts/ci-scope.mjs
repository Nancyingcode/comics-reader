import { execFileSync } from 'node:child_process';

// 只为已知不相关的路径跳过任务，配置、构建脚本和未知文件一律触发完整检查。
export function skippedChecks(paths) {
  const code = paths.filter((file) => !/^(?:[^/]+\.md|(?:docs|rules)\/.+\.md|tools\/tinker\/README\.md)$/.test(file));
  if (!code.length) return ['android', 'native', 'tinker'];
  if (code.every((file) => /^app\/src\/(?:main|test)\/java\/.+\.(?:java|kt)$/.test(file))) {
    return ['native', 'tinker'];
  }
  return [];
}

if (import.meta.main) {
  const base = process.argv[2];
  if (!/^[0-9a-f]{40}$/.test(base)) throw new Error('Invalid base commit');
  const files = execFileSync('git', ['diff', '--name-only', '--no-renames', '-z', base, 'HEAD'], {
    encoding: 'utf8',
  }).split('\0').filter(Boolean);
  for (const check of skippedChecks(files)) console.log(`${check}=skip`);
}
