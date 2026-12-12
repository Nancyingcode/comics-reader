import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { lint } from 'markdownlint/sync';

export function isDocument(file) {
  return /^(?:[^/]+|(?:docs|rules)\/.+|tools\/tinker\/README)\.md$/i.test(file);
}

function checkLink(file, href, paths) {
  if (!href || /^(?:[a-z][a-z0-9+.-]*:|\/\/|#)/i.test(href)) return;
  const target = decodeURIComponent(href.split(/[?#]/, 1)[0]);
  const resolved = path.posix.join(path.posix.dirname(file), target).replace(/\/$/, '');
  // 验收截图、APK 和签名归档只在本机保留，已入库的验收记录仍应检查。
  if (resolved.startsWith('work/') || (resolved.startsWith('outputs/') && !resolved.endsWith('.md'))) return;
  if (!paths.has(resolved)) return resolved;
}

export function lintDocs(files, read, tracked) {
  if (!files.length) return;
  const paths = new Set(tracked);
  for (const file of tracked) {
    for (let dir = path.posix.dirname(file); !paths.has(dir); dir = path.posix.dirname(dir)) paths.add(dir);
  }
  const localLinks = {
    names: ['local-links'],
    description: '本地链接目标不存在',
    tags: ['project'],
    parser: 'micromark',
    function: ({ name, parsers }, report) => {
      function visit(tokens) {
        for (const token of tokens) {
          if (token.type === 'resourceDestinationString' || token.type === 'definitionDestinationString') {
            const missing = checkLink(name, token.text, paths);
            if (missing) report({ lineNumber: token.startLine, detail: missing });
          }
          if (token.children?.length) visit(token.children);
        }
      }
      visit(parsers.micromark.tokens);
    },
  };
  const results = lint({
    strings: Object.fromEntries(files.map((file) => [file, read(file)])),
    customRules: [localLinks],
    noInlineConfig: true,
    // 中文说明和验收表格保留原段落，不按英文行宽切分。
    config: { default: true, MD013: false, MD024: { siblings_only: true } },
  });
  const errors = results.toString();
  if (errors) throw new Error(errors);
  console.log(`已检查 ${files.length} 份 Markdown 文档及本地链接。`);
}

if (import.meta.main) {
  const root = fileURLToPath(new URL('../../..', import.meta.url));
  const paths = execFileSync('git', ['ls-files', '--cached', '--others', '--exclude-standard', '-z'], {
    cwd: root, encoding: 'utf8', windowsHide: true,
  }).split('\0').filter((file) => file && existsSync(path.join(root, file)));
  const decoder = new TextDecoder('utf-8', { fatal: true });
  lintDocs(paths.filter(isDocument), (file) => decoder.decode(readFileSync(path.join(root, file))), paths);
}
