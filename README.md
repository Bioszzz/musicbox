# 曲库壳（MusicBox）

把本地曲库网页包一层原生外壳，让通知栏、锁屏、蓝牙耳机能控制播放。

当前版本 **0.0.10**（`versionCode 10`）。

这个仓库只放壳本身（几个 Java 文件和构建脚本），**不含任何歌曲、歌词或数据**。

## 它解决什么

浏览器能出通知栏媒体卡片，但**锁屏控制经常被厂商系统挡掉**——浏览器发的通知不算"音乐播放器"。

这个壳是原生 App 身份，自己注册 `MediaSession` + 前台服务，系统就当成播放器对待，锁屏卡片、蓝牙耳机按键全走原生那一套。

**声音还在网页里放。** 壳只负责发卡片、接媒体键，再把命令转给网页的 `<audio>`。

通知卡片是**自己画的**（两张深色布局：收起态、展开态），不是系统的 `MediaStyle` 模板——
那个模板根本不渲染进度条。展开后照 QQ 音乐做：圆角深灰卡片、真实专辑封面（圆角）、
歌名歌手、右上角投屏圆钮、`00:23 ──●── 01:50` 时间轴，
下面一排「词 / 上一首 / 播放 / 下一首 / 收藏」。图标全是 Canvas 画的实心样式（照 QQ 音乐，
不用系统老图标），网页每秒上报一次播放位置，进度条跟着走。
「词」点开直接滚到当前歌词行，「收藏」改的是网页里那个收藏状态，
「投屏」临时也指向歌词页（没有真正的投屏功能，不放空按钮）。

**收起态和展开态发的是同一张大卡**（`setCustomContentView` 和 `setCustomBigContentView`
都传 big 布局）。原因：华为锁屏拿 `customContentView` 画卡片，之前传的是紧凑小卡，
锁屏上就变成「QQ 音乐大卡 / 我们小卡」的落差。只发一张大卡，锁屏和通知栏就都是大卡。
代价是通知栏没展开时卡片也偏高。

封面来自 MP3 内嵌的 ID3 APIC 图：后端 `/api/cover?name=...` 用标准库解析并返回图片，
网页把完整 URL 报给壳，壳下载后裁成圆角塞进通知卡片和 MediaSession（锁屏卡片也是系统从
MediaSession 读的，所以封面会显示在锁屏）。没有内嵌封面时回退成「深色渐变 + 歌名首字」。

## 装之前要做的三件事

### 1. Termux 允许外部调起（只做一次）

壳点开时要让 Termux 起本地服务，走的是 Termux 的 `RUN_COMMAND` 接口，默认关着：

```sh
echo allow-external-apps=true >> ~/.termux/termux.properties
```

然后**彻底退出 Termux 再打开**（或执行 `termux-reload-settings`）。

> 不开这个开关，壳点开只能看到错误页。配置改了不重启 Termux 不生效。
> 用 F-Droid 版 Termux；Play 版早停更，`RUN_COMMAND` 行为不保证。

### 2. 通知权限

Android 13 起装完第一次打开会弹一次「允许发送通知」，点允许。

没给的话通知栏没有媒体卡片，但**锁屏和蓝牙还是能用的**，只是看不见。

> 如果卡片出来了但**锁屏上看不到**：进「设置 → 通知 → 曲库」，把通知类别里的
> 「播放控制」的**锁屏通知**改成「显示所有内容」。华为/荣耀还要顺手关掉这类通知的「静默」。

### 3. 允许安装未知应用

因为壳能自己更新，第一次更新时会跳到设置页，需要打开一次
「设置 → 应用 → 曲库 → 安装未知应用 → 允许」，之后就再也不问了。

这不是多此一举：Android 8 起任何 App 想装 APK 都必须走这一道。

## 启动流程

1. 先扫常见端口（8000/8080/5000/8888/3000/8001），看服务是不是已经在跑
2. 没跑，等界面到前台再通过 Termux 执行 `启动歌词工具.sh <端口>`（带 `MUSIC_NO_BROWSER=1`，不弹第二个浏览器）。
   这一步必须在前台做——Android 8+ 不允许后台应用 `startService`，在 `onCreate` 里直接调会被拒。
   启动命令用 `setsid + nohup` 把 Python 脱离 Termux 会话，所以你在 Termux 里 Ctrl+C 或手动 exit
   都不会再杀死服务。等待页有转圈和秒数提示，不会像假按钮。
3. 每 0.5 秒探一次，最多等 20 秒
4. 起不来就显示连接设置页，能改**目录**和**端口**再重试

端口不用管：已经在跑的会自动认出来；要新起就从上次成功的端口开始试。
默认目录 `/storage/emulated/0/我的工具/music`。这个连接设置页也能从**设置 → 连接设置**主动打开。

按返回键不退出，退到后台，保住 WebView 里的播放。
右上角电源按钮是真退出：停掉本地曲库服务并关掉应用。
再点桌面图标会自动把服务重新拉起来，不用回 Termux 手动跑。

## 自动更新

壳启动 5 秒后**静默**查一次 Gitee 发行版：

- 没新版：不吭声
- 有新版：弹框问一句，点了就下载（带进度百分比，不再只写「请稍等」）
- 下载完由系统弹安装确认，点「安装」覆盖旧版
- 成功或失败都会弹窗说明，失败时把系统原文也一并显示

也可以手动查：**设置 → 更新 → 播放器 APK**（只有装在壳里才会出现这一行，旁边显示当前版本号）。
同一个地方还有「曲库」那一行，走 git 拉歌词和脚本，两个更新都不必进 Termux。

工作原理：匿名读 `https://gitee.com/api/v5/repos/Bioszzz/musicbox/releases/latest`，
从 `assets` 里挑 `MusicBox-*.apk`（这个列表里混着 Gitee 自动打的源码 zip，必须按前缀筛），
下载后交给 `PackageInstaller` —— 系统 API，不需要 FileProvider，也不需要存储权限。
**全程不带令牌**，因为仓库是公开的。

## 构建

需要 Android SDK（build-tools 35、platform android-34）和 JDK。没有 Gradle。

```sh
export ANDROID_HOME=/path/to/android/sdk
sh build.sh
```

出来 `MusicBox.apk`（debug 签名，直接装）。

> build-tools **必须 35.0.0**。34 的 `d8` 在 JDK 21 下会 NPE。

## 发版

```sh
python 发发行版.py            # 读 AndroidManifest 的 versionName → 建发行版 → 传 APK
python 发发行版.py --dry-run  # 只看要干什么
```

附件名带版本号（`MusicBox-0.0.4.apk`），历史版本互不覆盖，壳也靠这个名字认版本。
令牌放 `音乐词元.txt` 或环境变量 `GITEE_TOKEN`，权限要勾 `projects`，
**仓库范围必须包含 `Bioszzz/musicbox`**（Gitee 的令牌是按仓库授权的，没勾就是 404）。

版本号规矩：`主.次.修订`，主位和次位不轻易动，改 bug 只走修订位。
`versionCode` = `主×10000 + 次×100 + 修订`。

## 结构

| 文件 | 干什么 |
|---|---|
| `MainActivity.java` | 全屏 WebView；探端口、调 Termux 起服务、失败兜底页；返回键退后台不销毁 |
| `PlayerService.java` | 前台服务 + MediaSession + 媒体通知卡片 |
| `Updater.java` | 查 Gitee 发行版、下载 APK、交给 PackageInstaller |
| `InstallResult.java` | 安装结果回执（系统把安装确认界面的 Intent 塞回来，得自己启动） |
| `AndroidManifest.xml` | 权限、组件声明 |
| `build.sh` | aapt2 → javac → d8 → zipalign → apksigner |

## 已知取舍

- 封面优先用 MP3 内嵌图；没有内嵌图时回退成现场画的「渐变 + 首字」。
  所以曲库里的歌如果只是从视频转成 mp3、没封面，卡片上还是首字图。
- 锁屏卡片的**布局**是系统从 MediaSession 渲染的，应用改不了样式；能控制的是封面/歌名/歌手/进度。
  要锁屏也出卡片，得在系统设置里把「播放控制」通知的锁屏可见性设成「显示所有内容」。
- 不引第三方库，`MediaSession` / `Notification.MediaStyle` / `PackageInstaller` 全用系统自带的。
- 网页那头有 `window.__nativeCmd` 桥接，普通浏览器里完全不生效，不影响原有用法。
- 跨 App 执行命令没有别的正路：非 root 拿不到 Termux 的私有目录，`RUN_COMMAND` 是 Termux 官方留的口子。
- 通知通道的重要性**建好就改不动**（只有用户能改），所以通道 id 带版本号（现在是 `playback_v2`）。
  想换重要性只能换 id 重建，旧通道在设置里会留一条空壳。
