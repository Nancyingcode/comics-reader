# 为阅读器制作 Tinker 补丁

当前阅读器支持 DEX 补丁，适用于打包进 Kotlin/Compose 字节码的修改。需要变更 Manifest、原生库或 Android 资源时，应发布新宿主。首次启用需安装包含 Tinker 和渠道配置的签名宿主。

1. 用 JDK 17 及项目现有 Android 工具链构建宿主。在现有发布构建命令中传入 `-PkaiOtaQueryUrl=https://<域名>/v1/channels/<渠道 UUID>/tinker/updates` 和 `-PkaiTinkerId=<宿主标识>`。归档分发给用户的**最终签名 APK**，并将其身份登记到后台。未配置查询地址时，阅读器隐藏“检查热更新”。
2. 从同一宿主源码制作候选 APK，保留渠道、TINKER_ID、包名、versionCode、签名和构建配置，仅加入要发布的代码改动。每个补丁均以归档的宿主为起点，并包含该基线至今需要保留的修改。
3. 从阅读器仓库根目录运行下列命令。示例使用无空格的绝对路径，输出目录必须是新目录。签名密码由 `jarsigner` 交互读取。

   ```powershell
   .\gradlew.bat -p tools/tinker run --args="D:/release/base.apk D:/release/candidate.apk host-a D:/release/patch-1"
   jarsigner -keystore D:/keys/reader.jks -sigalg SHA256withRSA -digestalg SHA-256 -signedjar D:/release/patch-1-signed.apk D:/release/patch-1/patch_unsigned.apk reader
   ```

   签名示例适用于 RSA 宿主密钥。工具将宿主 APK 摘要写入 Tinker 包元数据，使平台可以在归档时核对基线。后台只需要签名后的补丁文件。

4. 在渠道的“原生基线”页选择已登记的宿主，上传补丁，保存草稿后点击“发布补丁”。
5. 在阅读器书库的“更多”菜单点“检查热更新”。显示“补丁已就绪，下次冷启动生效”后，结束阅读器进程并重新打开。仅切换到后台可能保留原进程。

## 局域网正式直装渠道

当前正式基线为 `io.github.kai.reader` 的 0.4.3（7），TINKER_ID 为 `kai-reader-0.4.3-v7-lan-1`。为保留覆盖升级能力，Release APK 和补丁沿用旧版的本机 Android Debug 签名。已安装 [0.4.2 基线](../../outputs/releases/0.4.2/baseline.json) 的设备需要覆盖安装一次 0.4.3 才能使用 NSD。

制作补丁 2 时使用 [0.4.3 登记清单](../../outputs/releases/0.4.3/baseline.json) 中的最终签名 APK。以清单的 `sourceBaseCommit` 为起点，在独立构建目录解开同目录的 `source-overlay.zip`，再将 [补丁 1 的 ReaderUpdates.kt](../../outputs/releases/0.4.3/patch-1/ReaderUpdates.kt) 放回 `app/src/main/java/io/github/kai/reader/`，叠加后续修改。该基线没有包含当时工作区未提交的重构。请核对清单中的 SHA-256，重新构建的同版本 APK 可能具有不同摘要。

在平台仓库运行 `docker compose up -d --wait postgres`，更新代码后先运行 `npm run build`，再运行 `npm run start:lan`。电脑和阅读器需要处于同一支持 mDNS 多播的 IPv4 子网。阅读器通过 Android NSD 发现 `_kai-ota._tcp`，校验服务名、端口、TXT 版本、主机名和渠道后，仅用发现的地址连接原 HTTPS 域名 `kai-reader-ota.local:8443`。发现不可用时回退到系统解析。Android 17 及以上首次查询时需允许本地网络访问。

电脑浏览器打开[本机管理后台](http://127.0.0.1:3100/admin)，选择“开卷漫画阅读器 → 开卷 → 生产 → 正式直装 → 原生基线”，按设备的 TINKER_ID 和 APK 摘要选择基线。参见 [PICO Neo 3 局域网验收](../../outputs/stage-nsd-validation/验收记录.md)。
