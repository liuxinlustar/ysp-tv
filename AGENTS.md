# AGENTS.md

给在这个仓库里干活的 AI / 开发者看的。用户向的功能说明在 `README.md`，这里只写改代码、打包、测试时必须知道的事。

## 项目是什么

Android 电视 / 手机直播 App（`com.ysp.tv`，纯 Java，没有 Kotlin 代码）。两条播放路径：

| 路径 | 用在哪 | 实现 |
|---|---|---|
| 网页 | 内置 48 个台的默认路径 | WebView 打开 `yangshipin.cn`，`assets/inject.js` 负责换台、清浮层、选清晰度、上报状态 |
| 原生 | 内置源频道，以及有省台公开线路的卫视 | media3 ExoPlayer 硬解（`NativePlayer`），地址来自内置 Node 服务 |

用户从直播源分组里选的台，如果线路不到 1080P 或放不了，而 1～48 号里有同名的台，就改放那个内置频道（代码里叫“替身”，`twin`）：`currentIndex` 仍是用户选的，实际在放的用 `playing()` 取，两者不要混用。替身 12 秒没画面就退回原线路，10 分钟内不再试。

目标：换台 5 秒内出画面、播放不卡、优先 1080P；能走原生就不走网页（网页的分片要用 JS 解密，老电视 CPU 吃力）。

## 代码地图

`android/app/src/main/java/com/ysp/tv/`

- `MainActivity`：界面装配、换台主流程、网页与原生播放的切换。新功能尽量不要再往这里堆。
- `Channel` / `Lines`：内置频道表 / 卫视的原生备选线路（从 m3u 里按台名匹配）。
- `NativePlayer`、`WebQuality`、`WebTrim`：原生播放器、网页清晰度偏好、拦掉网页里用不到的脚本。
- `ChannelPanel`、`SwitchOverlay`、`DigitInput`、`TouchLayer`、`Keys`：列表、换台黑幕、数字选台、手势、按键归类。
- `SettingsDialog`、`StartupDialogs`、`BootProgress`：设置、启动弹窗、服务启动进度。
- `BuiltinService`（开关与兼容性判断）→ `ServiceLink`（主进程侧：拉起、等端口、意外退出后重启）→ `IptvNodeService`（独立 `:iptv` 进程）→ `NodeRunner`（解压代码、启动 Node）。
- `IptvSource`：拉取并解析 `http://127.0.0.1:1905/interface.m3u`。
- `Updater` / `AppUpdater`：内置服务更新 / App 整包更新。
- `Io` / `Ui`：文件、HTTP、解压 / 提示、剪贴板、设置项。写新工具函数前先看这两个类。

`android/app/src/main/assets/`

- `iptv.zip`：上游 [akiralereal/iptv](https://github.com/akiralereal/iptv) 的精简包，**由脚本生成，不要手改**。
- `iptv-bootstrap.mjs`：Node 入口，每次启动都会覆盖写进代码目录。对上游源码的修改都在这里、加载时完成，不改上游文件。

## 构建

需要 JDK 17、Android SDK 36、`build.gradle` 里写明的 NDK 与 CMake 版本（缺了 Gradle 会自动下载）。

```bash
cd android && ./gradlew :app:assembleRelease
```

- 产物在 `android/app/build/outputs/apk/release/`。复制到仓库根目录时命名为 `YSP-TV-<versionName>-universal.apk`（`*.apk` 不进 git）。
- 每次发到设备上的包都要递增 `versionCode` 和 `versionName`（`2.1.1-fixN`）。内置服务是否重新解压看的就是 `versionCode`，换了 `iptv.zip` 不加版本号等于没换。
- 安装包必须同时含 `arm64-v8a` 和 `armeabi-v7a`。服务的 JS 是两种架构共用的一份，只有 `libnode.so` 和 JNI 桥分架构，两份引擎约占 31 MB。
- 已开启 R8。自己的类不改名；JNI 类和 `@JavascriptInterface` 方法的保留规则在 `proguard-rules.pro`，新增反射或 JNI 时要同步。

## 不能动的设定

- **`targetSdk` 停在 28**：29 起 SELinux 不再放行可执行匿名内存，Node 的 V8 一启动就崩。
- **Node 跑在独立进程**：原生崩溃只影响 `:iptv`，不能挪回主进程。
- **内置服务默认关闭**：不兼容的设备不该因为它闪退。
- **抓源要等首台出画面后再开始**：两者同时抢 CPU，电视上两边都慢。

## 升级内置服务

1. 取上游 tag 的源码，`npm install --omit=dev`，打成文件在根目录的 zip。
2. `python3 tools/slim-iptv.py <原始.zip> <输出.zip>`（需要 ffmpeg，约 1 分钟），结果覆盖 `assets/iptv.zip`。
3. 逐个核对 `package.json` 的依赖和源码里的 `import`（含动态 `import()`），更新脚本的 `ROOT_DEPS`；漏掉动态依赖不会报启动错误，只会少频道。
4. 核对 `DROP` 里的文件没有被引用。根目录的 `IPTV.m3u`、`IPTV-overseas.m3u` 像数据，其实启动时要读，不能删。
5. 看日志：不能出现 `patch not applicable` 或 `unsupported \p{…}`。
6. 对比升级前后的频道数（5.34 时约 845～852，地方台官网连不上时会少几个）。

**内置的 Node 不带 ICU**，电脑上能跑不代表 App 里能跑：

- `Intl` 整个不存在。引导脚本只补了上游用到的 `DisplayNames`、`DateTimeFormat`（仅北京时间年月日）、`Collator`，新用法要接着补。
- 正则的 `\p{…}` 是语法错误，会让整个服务起不来，由引导脚本在加载时换成字符区间。
- `normalize()` 不起作用，`localeCompare` 按编码排序。

## 测试

没有自动化测试，靠实机。**先模拟器，没问题再上电视。**

- 模拟器从快照恢复后时钟可能慢几小时，央视频和咪咕都会取不到流；先核对 `adb shell date`，不对就用 `-no-snapshot` 冷启动。
- 咪咕线路在走代理的网络下一律 403，只能在电视上测。未登录时它最高只有 540P。
- 模拟器是 arm64，跑不了 32 位库；电视是 Android 9、32 位、2 GB 内存，很多问题只在电视上出现（CPU 慢、先后顺序不同）。
- 出画面的耗时看日志：`adb logcat -s ysp-tv`，找 `picture after …ms via web|native`。服务日志的标签是 `ysp-node` 和 `NODEJS-MOBILE`，也可以在设置里看。
- 用单独包名的测试版时，端口也要换（如 1906），否则会和正式版的服务冲突。
- 正式包开了 R8，最终验证要用不可调试的正式包，不能只测调试包。

每次至少过一遍：冷启动、覆盖升级后的首次启动、上下键 / 数字键换台、列表与页签、原生和网页各几个台、后台返回、内置服务开启 / 崩溃恢复、设置里各项，最后查 `FATAL`。

脚本测试容易踩的坑：

- 数字键 `n` 的键值是 `7+n`；键值 3 是 HOME，不是数字。
- 弹窗会吃掉按键，先确认窗口数只有 1 个。连发两次返回键会退出应用。
- 启动后 90 秒内强杀或重装，下次会弹“上次启动异常”，属正常。
- 电视刚唤醒时桌面会盖住应用，要等几秒再打开。
- 刚升级后的一两分钟在解压和抓源，换台会偏慢；测速等它结束。

### 在用户的电视上测试

- 动手前确认没人在用（看最近有没有实体遥控器按键）。
- **全程静音**：先记下音量，设为 0 并确认生效后再唤醒；结束后先待机，再恢复原音量。
- 用 `pm install -r` 覆盖安装，不要卸载或清数据。
- 删掉自己传上去的临时文件。

参考耗时（电视，2.1.1-fix20）：冷启动 9～11 秒，网页换台 3.3～5.1 秒，原生换台 1.5～1.7 秒。明显变差就是回归。

## 踩过的坑

- App 刚升级、新服务还没解压时，磁盘上的服务版本号是旧的。判断前先问 `NodeRunner.codeCurrent()`，否则会误报有更新。
- 上游在列表没生成时返回 503（旧版是 200 加“获取失败”），不能当成有效列表。
- Node 自己退出时必须结束 `:iptv` 进程，主进程才收得到断开通知并重启它。
- 网页渲染进程崩溃后界面会重建（`savedInstanceState != null`），这时直接接着播，不要再弹启动提示。
- 服务的在线更新只换源码、不装依赖，上游新增依赖时会被拒绝，只能随安装包升级。
- App 整包更新指向 `joelee7928/ysp-tv` 的 Release，签名和本仓库自己打的包不同，不能互相覆盖安装。

## 约定

- 注释、提交信息、界面文案用中文；注释写“为什么”，不复述代码。
- 提交标题格式：`v<versionName>: 改了什么`。未经用户同意不要提交、推送或往电视上安装。
- 整个项目是 GPL-3.0，引入依赖前先确认许可兼容。
