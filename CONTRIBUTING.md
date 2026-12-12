# 贡献指南

从仓库根目录运行以下命令。Android 环境与调试包构建见 [README](README.md)。

## 安装提交检查

开发工具使用 Node.js 24.4 或更高版本、pnpm 11.8.0。如果仓库已有自定义 Hook 路径，先核对入口再安装。重建依赖前，确认并停止占用本仓库依赖的进程，保留其他项目正在运行的服务。

```powershell
pnpm --dir tools/quality install --frozen-lockfile
pnpm --dir tools/quality run hooks:install
git config --get core.hooksPath
```

最后一条应输出 `.husky/_`。第一次提交这套工具时，Hook 入口、配置、脚本与锁文件应一并暂存，否则 Hook 会提示检查入口与索引不一致。其他人克隆后需在各自仓库安装 Hook。

## 提交信息

采用 `type(scope): 描述`，每次提交只包含一个可独立说明的任务。

```text
feat(reader): 增加连续章节阅读
fix(webdav): 修复返回书库时目录位置丢失
test: 补充远程文件版本变更用例
```

- 类型可用 `feat`、`fix`、`refactor`、`perf`、`style`、`test`、`docs`、`build`、`ci`、`chore`、`revert`。
- 范围可省略，未登记的范围给出警告。推荐值见 [Commitlint 配置](tools/quality/commitlint.config.mjs)。
- 标题最多 72 个字符，描述最多 50 个字符，允许中英文混排，末尾不加中英文句号。正文单行超过 100 个字符给出警告。
- Git 生成的标准合并和回退消息可通过。检查只针对新提交，保留已有历史。

可直接检查消息或本地分支的提交区间。

```powershell
'fix(reader): 修复长图进度恢复' | pnpm --dir tools/quality run commitlint --verbose
pnpm --dir tools/quality run commitlint --from main --to HEAD --verbose
```

## 本地检查

`pre-commit` 从 Git 索引读取即将提交的文件，支持部分暂存和首次提交。按文件类型执行 Markdown、脚本、JVM 源码或 C++ 检查。纯文档提交跳过 Android 构建。若检查脚本或相关配置有未暂存差异，先核对提示的文件，再选择本次提交应包含的配置。Hook 不自动格式化或重新暂存文件。`commit-msg` 校验提交信息。

| 需要检查的内容 | PowerShell 命令 |
| --- | --- |
| 当前暂存区 | `pnpm --dir tools/quality run lint:index` |
| Markdown 及本地链接 | `pnpm --dir tools/quality run lint:docs` |
| 开发脚本与文档 | `pnpm --dir tools/quality run lint` |
| 提交规则与工具回归 | `pnpm --dir tools/quality test` |
| Kotlin、Java 编译 | `.\gradlew.bat :app:compileDebugKotlin :app:compileDebugJavaWithJavac` |
| 代码质量检查 | `.\gradlew.bat qualityCheck` |
| Kotlin 静态检查 | `.\gradlew.bat detekt` |
| 历史问题报告 | `.\gradlew.bat qualityReport` |
| 严格格式检查 | `.\gradlew.bat spotlessCheck` |
| JVM 单元测试 | `.\gradlew.bat :app:testDebugUnitTest` |
| Android 调试包 | `.\gradlew.bat :app:assembleDebug` |
| C++ 格式与静态分析 | 构建调试包后执行 `node tools/native/check.mjs --check` |
| Tinker 工具 | `.\gradlew.bat -p tools/tinker build` |
| 发布前检查与构建 | `.\gradlew.bat :app:lintRelease :app:assembleRelease` |

修改文档时先运行文档检查。修改阅读器行为时补充对应的单元测试，按[验收用例](docs/README.md)验证受影响的实际操作。改变 Room 结构时另查 `git status --short -- app/schemas`，确认历史快照和预期迁移一致。

## 处理历史问题

`qualityCheck` 比较 ktlint、Eclipse JDT、Detekt 和 Android Debug Lint 的报告与[历史基线](config/baseline)。Detekt 通过独立 CLI 做轻量分析，编译和 Android Lint 补充类型与 Android API 检查。Java 编译额外检查过时 API、未检查的类型转换和原始类型。

- 运行 `qualityReport` 可在 `build/reports/quality/` 查看各项 TSV 和 Kotlin 诊断 XML。Android Lint 详细报告在 `app/build/reports/`。
- TSV 三列依次记录相对路径、规则和计数。新增文件初始额度为零，旧文件按每条规则分别限量。Java 格式计数为修正差异的增删行数，文件规模计数为超过 500 行的数量。同文件同规则的等量替换需要在评审中核对。
- 修复历史问题后，检查对应的报告并调低计数。某项归零时同步删除该行。不要把新报告整体覆盖到基线。原生检查按行内容、列号和规则比对，使用 `node tools/native/check.mjs --report` 核对详情。
- `spotlessCheck` 严格检查全部自有 JVM 源码和 Gradle 脚本，历史差异也会导致它失败。先确认改动范围再手动运行 `.\gradlew.bat spotlessApply`，它会写回文件。避免在功能改动中夹带无关格式化。

## 持续集成

[Android 检查工作流](.github/workflows/android-checks.yml)检查 PR 的新增提交和合并结果。只有目标提交已通过主线完整检查时，纯文档 PR 才跳过 Android 构建，纯应用 Kotlin 或 Java 改动可跳过独立的原生分析和 Tinker 工具构建。配置变化、未知路径或无法确认主线结果时运行全套检查。

推送到 `main` 时执行完整调试检查。手动运行或推送 `v*` 标签时追加 Release Lint 和未签名 Release 构建。工作流不签名、发布 APK 或投放 OTA 补丁。

开发约定见 [Kotlin](rules/kotlin-style-guide.md)、[Compose](rules/compose-style-guide.md) 和[原生代码](rules/native-style-guide.md)。
