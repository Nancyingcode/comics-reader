# 开卷漫画小功能免安装更新规划

2026-12-12 已采用 Tinker 和本机 over-the-air-platform 的局域网正式直装渠道。0.4.2 已在 Galaxy Tab S7+ 覆盖升级并保留书库与进度，正式补丁 1 已通过应用内 HTTPS 下载和冷启动验收。后续发布以[补丁制作说明](../../tools/tinker/README.md)为准。下文保留最初的选型与试验计划。

2026-12-11 已完成「收藏且未读」试验。使用独立 Tinker 补丁工具和测试宿主，在 Galaxy Tab S7+（API 33）与模拟器（API 36）上均通过免覆盖安装的 Compose 筛选验证。当前 AGP 无法直接应用 Tinker 1.9.15.5 的 Gradle 插件；下文的工具链风险在这两个环境已定位到插件接入方式。[设备验收与构建记录](../../outputs/stage-tinker-validation/验收记录.md)

目标是让用户装一次带热更新能力的阅读器，后续收到兼容的小功能时，下载更新、下次打开应用即可使用。首个验收例子是**在现有书库加「收藏且未读」筛选**。更新前后使用同一份已安装 APK，点击筛选后得到不同的书单。

## 选哪条路线

| 适用场景 | 候选方案 | 阅读器要做的改动 |
| --- | --- | --- |
| 继续用 Kotlin/Compose 修改已有页面，走 APK 直装渠道 | **优先验证腾讯 Tinker**。它是 Android 补丁框架，可更新 DEX 和部分资源。其发布版 Gradle 插件仍调用 `applicationVariants`，本项目是 AGP 9.2.1、Gradle 9.4.1、Compose 编译插件 2.4.10、target SDK 37，已实测插件配置失败，独立差分工具可用。[Tinker 项目](https://github.com/Tencent/tinker) · [发布版插件源码](https://github.com/Tencent/tinker/blob/v1.9.15.2/tinker-build/tinker-patch-gradle-plugin/src/main/groovy/com/tencent/tinker/build/gradle/TinkerPatchPlugin.groovy) · [阅读器工具链](../../build.gradle.kts) | 隔离宿主已完成交互验证。接入正式宿主和分发后台前，需补测失败恢复及支持设备。 |
| 高频变化的是书单、筛选、设置等独立页面，希望托管更新 | **Expo Update（EAS Update）+ 局部 React Native**。官方提供现有 Android 应用的接入方案，支持更新兼容宿主的 JS、样式和图片。[现有原生应用接入指南](https://docs.expo.dev/eas-update/integration-in-existing-native-apps/) · [运行时兼容规则](https://docs.expo.dev/eas-update/runtime-versions/) | 只把需要频繁更新的页面放进 RN。书架数据、详情导航、阅读渲染和解码继续由 Kotlin 提供。后续调用已有接口的小功能可直接发布业务包。 |
| 同样采用局部 RN，希望自己托管发布 | **本机 over-the-air-platform + 本机 RN 模板**。平台已支持按 `runtimeVersion` 分配签名业务包、灰度、暂停及恢复发布。模板当前支持业务 JS 更新，新增本地图片或改变基础依赖仍需新原生包。 | 阅读器需接入 RN/Hermes，并适配模板的拆包、原生指纹和首次启动确认。采用这一方案时由本机加载器管理业务包。 |

**选择建议。** 直装场景的 Tinker 试点已验证一个现有 Compose 页面的交互改动。若当前构建或目标设备无法稳定应用和撤回补丁，转用 Expo 的独立业务页面。若计划通过 Google Play 分发，则直接评估业务页面路线，Play 限制应用从 Play 以外下载 DEX、JAR 和原生库。[Google Play 分发政策](https://support.google.com/googleplay/android-developer/answer/9888379?hl=en)

## 第一个验证：APK 不变，筛选行为改变

1. **准备可复现的书库。** 在测试设备放入已读收藏、未读收藏、未读未收藏各一本。现有书籍摘要已经包含 `isFavorite` 和可空的 `lastReadAt`，该功能只需组合两个条件，无需改 Room 表。在当前书库入口可直接验证选中结果后仍能打开详情。[书籍字段](../../app/src/main/java/io/github/kai/reader/LibraryDatabase.kt) · [书库列表](../../app/src/main/java/io/github/kai/reader/LibraryScreen.kt)
2. **直装原生补丁试点。** 用当前项目工具链构建一个含加载器的签名 Release 宿主，记录其 APK 摘要、`versionCode` 和补丁基线标识。用同一套配置构建含新筛选的候选版，生成专属于该基线的签名补丁。设备只安装宿主一次，之后只下载补丁。下次冷启动，筛选应只列出那本未读收藏书。验收同时核对设备安装 APK 的摘要和版本号不变。
3. **采用业务页面时的等价试点。** 首个宿主在「书库 → 更多」内置一页可离线使用的书单。Kotlin 提供书籍 ID、名称、收藏状态、上次阅读时间，以及按 ID 打开详情的动作。随后只发布 TypeScript 改动，给这页加同一个筛选。Room、WebDAV 凭据和文件读取继续留在原生层。新增原生接口时随下一版宿主交付。
4. **用真机决定能否推广。** 在 Galaxy Tab S7+ 和 PICO Neo3 上核对离线冷启动、下载中断、错误基线、损坏更新及坏版本恢复。失败时原书库和正文应仍能打开，书架、目录授权、离线章和页内进度可用。PICO 另测手柄选择、返回。原生补丁还需在最低支持 API 26 和目标 API 37 验证冷启动，按实际通过的系统与 ABI 范围放量。发布前比较包体增量、书库冷启动和首次打开功能页的耗时。[既有升级记录](../../outputs/stage3-android-validation/验收记录.md) · [PICO 验收环境](../../outputs/neo3-validation/验收记录.md)

## 验证通过后的发布流程

- **采用 Tinker。** 它提供补丁生成与加载。发布侧另需登记精确宿主基线、补丁编号、签名和摘要，提供设备可达的 HTTPS 下载、内测和暂停。若沿用本机平台，新增原生补丁制品类型，现有 RN 六文件接口只服务 RN 客户端。客户端应保留离线可启动的原版，试运行未确认时本地撤回；后台暂停只停止新分发。先在测试设备演练坏补丁及离线恢复，再向正式设备开放。
- **采用 Expo。** 宿主内置可用页面并接入 `expo-updates`，配置运行时版本、更新签名和内测渠道。Expo 托管的端到端更新签名需要 Production 或 Enterprise 套餐，选型时计入成本。在内测渠道验证候选业务包，发布到匹配的正式渠道。原生接口、权限或依赖变更时建立新宿主版本。[Expo Update](https://docs.expo.dev/eas-update/introduction/) · [更新签名](https://docs.expo.dev/eas-update/code-signing/)
- **采用本机 RN 平台。** 登记应用、渠道、不可变原生基线和 OTA 公钥。用模板 `ota:release` 签名，将业务包部署到签名绑定的 HTTPS 地址，再用平台 `ota:upload` 归档六文件并显式发布。下载完成后继续当前阅读，下次冷启动首次进入业务页并成功渲染后确认。试运行失败恢复上一可用包，已确认的坏版本可用更高 `bundleVersion` 恢复已知正常内容。本机依据为 `over-the-air-platform/README.md` 和 `react-native-application-template/docs/ota.md`。

现有 `0.4.1`（`versionCode=5`）没有热更新加载器，三条路线都需要先交付一次宿主 APK。本机两份 0.4.1 使用 Android Debug 证书，首次换独立正式证书涉及旧书库迁移。先在测试设备确认升版签名及数据保留，再向已有用户分发。Manifest 新增权限或系统组件等变更仍走 APK 升级。[应用配置](../../app/build.gradle.kts) · [Android 更新兼容条件](https://developer.android.com/google/play/app-updates)
