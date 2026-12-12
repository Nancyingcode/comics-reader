# 开卷漫画文档索引

## 设计与规划

| 文档 | 适合查阅的内容 |
| --- | --- |
| [技术选型与设计](architecture/漫画阅读器-技术选型与设计.md) | 导入规则、连续阅读、页内位置、远程访问和图像增强 |
| [分阶段开发任务与验收标准](plans/漫画阅读器-分阶段开发任务与验收标准.md) | 阶段 1 至 4 的样本、操作步骤、预期结果和历史验证 |
| [详情页预览优化规划](specs/漫画阅读器-详情页预览优化规划.md) | 点图跳页、长图预览和远程加载成本 |
| [动效升级规划](plans/漫画阅读器-动效升级规划.md) | 阅读工具栏、书库和远程目录切换 |
| [OTA 平台发布更新规划](plans/漫画阅读器-OTA平台发布更新规划.md) | 热更新方案比较与 Tinker 验证过程 |

规划文档保留了各阶段的版本和备选方案。制作补丁前请核对 [Tinker 工具说明](../tools/tinker/README.md) 中的实际宿主与发布条件。

## 验收记录

- [本地连续阅读](../outputs/stage1-android-validation/验收记录.md)、[书库与压缩包](../outputs/stage2-android-validation/验收记录.md)、[远程与离线](../outputs/stage3-android-validation/验收记录.md)
- [远程按页读取](../outputs/stage4-android-validation/验收记录.md)、[平板验收](../outputs/stage4-tablet-validation/验收记录.md)、[超分复测](../outputs/stage4-super-resolution-validation/验收记录.md)、[PICO Neo3](../outputs/neo3-validation/验收记录.md)
- [Tinker 隔离宿主](../outputs/stage-tinker-validation/验收记录.md)、[Tinker 平台联调](../outputs/stage-tinker-platform-validation/验收记录.md)
- [PICO Neo 3 通过 NSD 发现局域网正式渠道](../outputs/stage-nsd-validation/验收记录.md)

验收记录随仓库保存。文中的 APK、截图、日志和发布清单等本地产物位于 `outputs/` 或 `work/`，新克隆的工作区通常不包含这些文件。

## 开发与维护

- [构建调试包](../README.md) · [贡献指南](../CONTRIBUTING.md) · [协作说明](../AGENTS.md)
- [Kotlin 规范](../rules/kotlin-style-guide.md) · [Compose 规范](../rules/compose-style-guide.md) · [原生代码规范](../rules/native-style-guide.md)
- [超分模型和原生库许可](../app/src/main/assets/super-resolution/THIRD_PARTY_NOTICES.md)
