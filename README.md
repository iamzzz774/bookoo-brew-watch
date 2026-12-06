# BOOKOO Brew 手表版

这是一个面向 **国行 OPPO Watch X3（OWW261）** 的非官方手冲记录 App。手表直接连咖啡秤和选中的 MT80：在表上选豆、选滤杯、设粉量和水温，冲煮时看重量、粉水比、计时、流速及曲线。结束先保存到本地；配置好自己的 Brew Guide 后，手表有网即可直接同步，不必打开手机 App。

## 怎么用

1. 在 Releases 下载手表 APK，不要把 GitHub 自动生成的源码 ZIP 当作安装包。在已启用调试的手表上执行 `adb install -r bookoo-brew-watch-0.2.28.apk`。只有签名相同才能覆盖安装；不要为覆盖安装随意卸载并丢失本地记录。
2. 开启蓝牙。在国行 X3 的 Android 11 上开启定位服务并授权前台定位以扫描 BLE，应用不读取定位坐标。先让其他终端释放咖啡秤与 MT80。打开手表 App 后自动找秤；上一次选择 MT80 时也会自动找磨豆机，选手磨时不扫 MT80。
3. 只做本地记录可选「不使用咖啡豆」。要选云豆与直传笔记，先在「云连接」导入**自己的** Brew Guide/Supabase 配置。项目不附服务地址或账号。使用 `anon` 或 `publishable` 客户端密钥，不使用 `service_role` 或 secret key；请先为自己的实例配置访问控制，用户 ID 不是认证。见[云客户端说明](docs/cloud-client.md)。如配套手机端已发布滤杯和磨豆机预设，可在表上点「同步设备预设」。
4. 秤有有效读数后，首页左侧「开始」，右侧「去皮」。去皮只在待机时可用，不会开始计时。点「开始」后，手表开始记录，并向支持手动计时的已连接秤发送计时指令；结束时发送停止指令。App 不会切换秤的模式，计时指令失败不影响手表记录。MT80 只读取当前磨豆参数，不改磨豆机设置。
5. 「菜单 → 震动提醒」可设置最多 8 个时间点，均从点「开始」算起。可关闭或试震；冲煮结束或放弃后不再触发剩余提醒。
6. 已选择豆子的完整记录在笔记确认后按本杯粉量扣库存；选择不使用咖啡豆不扣库。长按删除只删手表本地副本。
7. 长按首页左下角（未连秤时显示「连秤」）可开始「仅计时」。本杯不连秤、不发秤指令；保存用时、滤杯、磨豆机、可用的研磨参数、粉量、水温及已选豆子，不生成重量、粉水比或曲线。没有云配置时保存到本地；有配置时可同步笔记，已有库存规则不变。

## 自行构建

已在 macOS 上以 JDK 17、Android SDK Platform 35、Build Tools 35.0.0、`zip` 和 OpenSSL 构建。默认 SDK 路径是 `~/Library/Android/sdk`，也可设置 `ANDROID_HOME`；按环境设置 `JAVA_HOME`。

```sh
sh scripts/build.sh --init-probe-signing  # 首次创建自己的本地签名
sh scripts/build.sh                      # 以后复用自己的本地签名
```

APK 输出至 `dist/`。本地签名只用于自己的构建，不能覆盖安装由其他密钥签名的版本。不要复制或提交签名文件和密码。`--with-test` 另外生成同签的 UI 测试包；不要当成正式 APK。

离线测试脚本位于 `tests/`。`test_cloud.sh`、`test_mt80.sh` 使用 Android SDK jar 和 Robolectric `android-all:15-robolectric-12650502`，可用 `ANDROID_JVM_JAR` 或 `MT80_ANDROID_RUNTIME` 指定。`test_manual_grind.sh`、`test_scale_phone_connection.sh` 还需 JUnit 4.13.2、Robolectric 4.14.1 及其依赖、对应的 `android-all-instrumented:15-robolectric-12650502-i7`、AndroidX Test Monitor 1.7.2 和 Espresso Idling Resource 3.6.1；用 `M2_REPOSITORY` 指定已准备的 Maven 缓存。SQLite 仪器测试说明见[本地记录](docs/local-brew.md)。

冲煮中 10 秒不操作会调暗屏幕，触碰恢复亮度，结束后恢复原亮度设置。国行 X3（OWW261）冲煮界面增加甩腕防熄屏适配，不修改系统熄屏设置。已在国行 X3 原签名覆盖安装，用户佩戴测试确认冲煮中甩腕不再熄屏。实体秤面板去皮及计时、多段实际震感仍待现场验证。

第三方协议及图标说明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
