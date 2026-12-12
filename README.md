# 开卷漫画

开卷漫画是一款 Android 连续滚动漫画阅读器。可以从本地图片目录、CBZ/ZIP、WebDAV 或 HTTPS 压缩包导入漫画，按章节阅读，保存离线章节，并从上次读到的页内位置继续。支持自动滚动、手柄操作、对比度调整和可选的端侧 2× 超分。

## 构建调试版

准备 JDK 17、Android SDK Platform 37、NDK `27.1.12297006` 和 CMake `3.22.1`。在 `local.properties` 中设置 `sdk.dir`，或设置 `ANDROID_HOME` 指向 SDK 根目录。构建版本以 [app/build.gradle.kts](app/build.gradle.kts) 为准。

从仓库根目录运行 Gradle Wrapper。以下示例使用 PowerShell，macOS 和 Linux 下将 `.\gradlew.bat` 换为 `./gradlew`。

```powershell
.\gradlew.bat :app:assembleDebug
```

调试包输出到 `app/build/outputs/apk/debug/app-debug.apk`。最低支持 Android 8.0（API 26）。首次试用时可在系统选择器中授权一个含有 `1.jpg`、`2.jpg` 的目录，打开章节，滚动后退出，再通过「继续阅读」验证进度恢复。

## 开发入口

| 路径 | 内容 |
| --- | --- |
| [app/src/main/java](app/src/main/java) | Kotlin、Compose、Room 及 Tinker 应用入口 |
| [app/src/main/cpp](app/src/main/cpp) | 超分 JNI 桥接与 ncnn 依赖 |
| [app/src/test](app/src/test) | 本地 JVM 单元测试 |
| [tools/tinker](tools/tinker/README.md) | 独立的 DEX 补丁制作工具和宿主要求 |
| [贡献指南](CONTRIBUTING.md) | 安装开发工具、提交规范和质量检查 |
| [文档索引](docs/README.md) | 技术设计、功能规划与验收记录 |
