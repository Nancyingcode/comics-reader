# 原生代码规范

自有代码位于 [app/src/main/cpp](../app/src/main/cpp)，采用 C++17。编译参数和 ABI 分支见 [CMakeLists.txt](../app/src/main/cpp/CMakeLists.txt)。

## JNI 与模型

- [Kotlin 桥接](../app/src/main/java/io/github/kai/reader/ReaderSuperResolution.kt)中的 `NativeSuperResolution` 与 [JNI 导出函数](../app/src/main/cpp/super_resolution.cpp) 按完整类名和方法名关联。调整包名或签名时必须同步验证动态库加载和真实调用。
- Kotlin 端串行调度模型初始化与分块推理。更改并发策略前需明确模型所有权及位图使用期限，取消任务时等当前原生调用结束后再释放资源。
- 使用 RAII 管理像素锁、文件和模型资源。先验证宽高、步幅、通道、图块和输出边界，再访问内存。计算像素预算时避免整数溢出。
- 原生失败通过约定的返回值交给 Kotlin 回退到原图。C++ 异常不得越过 JNI 边界。保留 32 位设备无推理功能时的加载路径。
- `third_party/`、模型权重和随包声明独立维护，格式化只针对自有源码。更新模型或库时核对[来源、许可和校验值](../app/src/main/assets/super-resolution/THIRD_PARTY_NOTICES.md)。

## 检查与验收

在仓库根目录设置 `ANDROID_HOME` 指向 SDK，使用项目指定的 NDK 和 Debug 编译数据库。

```powershell
.\gradlew.bat :app:assembleDebug
node tools/native/check.mjs --check
```

`--check` 运行 clang-format 和四种 ABI 的 clang-tidy，新增诊断会使检查失败。`--staged` 只检查暂存的手写源码格式。`--report` 列出包括历史问题在内的诊断。修复后按实际结果删减[格式基线](../tools/native/format-baseline.json)和[静态分析基线](../tools/native/tidy-baseline.json)中的对应条目。

涉及推理变动时，在支持的 64 位设备上检查图块接缝、透明通道、连续滚动取消及内存占用，并验证不支持推理时仍可阅读。原生库变化需随新宿主 APK 交付。
