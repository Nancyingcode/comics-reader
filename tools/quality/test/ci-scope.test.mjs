import assert from 'node:assert/strict';
import test from 'node:test';
import { skippedChecks } from '../scripts/ci-scope.mjs';

test('只在文件范围明确时精简主线已验证的 PR 检查', () => {
  const source = 'app/src/main/java/io/github/kai/reader/ReaderScreen.kt';
  assert.deepEqual(skippedChecks(['docs/README.md', 'AGENTS.md']), ['android', 'native', 'tinker']);
  assert.deepEqual(skippedChecks([source, 'rules/kotlin.md']), ['native', 'tinker']);
  for (const file of [
    'gradle/quality.gradle.kts', 'app/build.gradle.kts', '.github/workflows/android-checks.yml',
    '.editorconfig', 'app/src/main/cpp/file.cpp', 'config/baseline/format.tsv', 'tools/tinker/src/ReaderPatch.java',
  ]) {
    assert.deepEqual(skippedChecks([source, file]), []);
  }
});
