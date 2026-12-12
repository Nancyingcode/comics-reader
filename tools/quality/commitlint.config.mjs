const scopes = [
  'reader', 'library', 'bookshelf', 'detail', 'webdav', 'archive', 'image', 'offline',
  'sr', 'database', 'ota', 'native', 'android', 'tooling', 'lint', 'deps', 'test', 'docs', 'ci',
];

export default {
  extends: ['@commitlint/config-conventional'],
  plugins: [{
    rules: {
      'subject-no-cjk-full-stop': ({ subject }) => [
        !subject?.endsWith('。'), '描述结尾不要使用中文句号',
      ],
    },
  }],
  rules: {
    'header-max-length': [2, 'always', 72],
    'subject-max-length': [2, 'always', 50],
    'subject-full-stop': [2, 'never', '.'],
    'subject-no-cjk-full-stop': [2, 'always'],
    // 中文描述中的 WebDAV、JNI 等标识符应保留原有大小写。
    'subject-case': [0],
    'scope-enum': [1, 'always', scopes],
    'body-max-line-length': [1, 'always', 100],
    'footer-max-line-length': [0],
  },
  ignores: [(message) => /^(Merge|Revert) /.test(message)],
};
