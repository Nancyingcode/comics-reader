# 开卷漫画协作规范

使用中文沟通。开始改动前先读相关源码、配置和测试，保留用户已有修改。保持改动范围与任务一致，避免顺带批量格式化、迁包或更新无关依赖。

## 代码入口

- 应用为 Gradle 单模块 `:app`，Kotlin 和 Java 共用 [io.github.kai.reader](app/src/main/java/io/github/kai/reader)。修改前按需查阅 [Kotlin 规范](rules/kotlin-style-guide.md) 和 [Compose 规范](rules/compose-style-guide.md)。
- 超分桥接使用 C++17，遵循[原生代码规范](rules/native-style-guide.md)。保留第三方文件、模型资源、许可证和测试证书的原始内容。
- [Tinker 工具](tools/tinker/README.md)单独构建。提交检查由 `tools/quality` 管理，使用其 `pnpm-lock.yaml`。开发依赖与应用依赖分开维护。
- 新设计、计划、验收说明从[文档索引](docs/README.md)链接。历史验收路径保留在 `outputs/`，临时数据放在忽略的 `work/` 中。

## 改动边界

- 保留阅读进度、书架、离线章节和目录授权。涉及数据升级时覆盖旧数据迁移，避免用重建数据库掩盖失败。
- 关注 Manifest 注册名、Tinker 加载器和委托类名、JNI 导出符号、Room 类名与 Schema 路径之间的关联。涉及这些名称时先核对引用和升级条件。
- 测试使用自建样本与假凭据。不要将真实书库、账号、访问令牌、签名材料或带凭据的链接写入日志和仓库。
- 注释解释设计原因、并发约束和兼容条件。临时绕过须说明原因和移除条件。禁止通过扩大豁免、覆盖基线或削弱测试隐藏失败。

## 验证与提交

按[贡献指南](CONTRIBUTING.md)运行相关检查，说明已验证范围、失败原因和未覆盖项。无明确授权不提交、推送或发布补丁。
