<div align="center">

# [MeiloX](https://github.com/NEORUAA/MeiloX)

<img src="./screenshot/logo.png" width="120px" style="border-radius:12px"/>

### 一个精仿 AppleMusic 的多音源 Android 音乐客户端

![Android 12 or later](https://img.shields.io/badge/Android-12%2B-3DDC84?logo=android&amp;logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-blue)
![License](https://img.shields.io/badge/License-GPLv3-orange)
![Status](https://img.shields.io/badge/Development-In%20Progress-yellow)

</div>

---

Language: **中文** | [English](./README_en-US.md) | [日本語](./README_ja-JP.md)

## 项目简介

MeiloX 是一个基于 [Mei](https://github.com/ljyh223/Mei) 打造的多音源音乐客户端，默认安装可移除的网易云音源，使用 **Jetpack Compose** 构建，尝试把 iOS 27 下 AppleMusic 的体验带到 Android 上。

项目特色：

- 这是你能在安卓上用到的**最** iOS 的应用，没有之一；
- 这是**首个**支持某特定音源完整移动端协议的三方客户端；
- 支持拓展各种自定义音源。

> MeiloX 是非官方的个人开源项目，不隶属于各音源公司或 Apple；项目本身不提供音乐资源，音乐内容及相关版权归其权利人所有。

## 功能概览

- 特定音源的 Cookie/Mobile 完整协议登录与账号信息展示；
- 搜索歌曲、专辑、歌手和歌单；
- 播放队列、随机播放、循环播放和定时停止；
- 播放历史、喜欢的音乐、歌单管理和本地收藏；
- 专辑详情、歌手主页、每日推荐及 FM 播放；
- 逐字歌词与多语言歌词展示；
- Apple Music 风格全屏播放器、迷你播放器和歌词浮窗；
- 浅色/深色主题、动态专辑背景和 Liquid Glass 交互效果。
- 默认安装且可移除的网易云音源，支持拓展三方音源，以及按用户顺序自动切换播放音源。
- [插件市场](https://github.com/MeiloX/MeiloX-Source-Registry)、启动版本检查和自动更新，支持开发者提交 PR 上架。

功能仍在持续调整中，实际可用范围会随版本和音乐源接口状态变化。

音源的导入、配置和切换方式见 [音源使用](docs/music-sources.md)。开发者可参考 [插件规范与 SDK](docs/source-plugin-spec.md) 和 [架构与兼容迁移](docs/multi-source-architecture.md)。

## Android Auto 开发与测试

MeiloX 在 Android Auto 上是媒体类应用。车机界面由系统统一绘制，App 只通过 `MusicService`（Media3 `MediaLibraryService`）提供浏览树、搜索和播放控制，不需要也不能自定义车机布局。

### 环境

- 按上面的「Build from source」装好 JDK 21、Android SDK 37.0 和 Glasmio 源码。
- 在 Android Studio 的 SDK Manager → SDK Tools 里勾选 **Android Auto Desktop Head Unit Emulator**（DHU）。装好后在 `$ANDROID_HOME/extras/google/auto/` 下。
- 测试手机：Android 13 及以上（`minSdk = 33`），arm64 真机。App 只打 `arm64-v8a`，x86_64 模拟器装不上。
- 手机上装好 Android Auto（Android 10 以后系统自带，在「设置 → 已连接的设备 → Android Auto」里）。

### 打开 Android Auto 开发者模式

1. 在 Android Auto 设置页连续点 **版本** 10 次，确认开启开发者模式。
2. 右上角菜单 → **开发者设置**，打开 **未知来源**。不开的话，不是从 Play 商店装的调试包不会出现在车机上。
3. 右上角菜单 → **启动车机服务器**（Start head unit server）。

### 用 DHU 测试

```sh
./gradlew -Pglasmio.source=true :app:installDebug
adb forward tcp:5277 tcp:5277
cd "$ANDROID_HOME/extras/google/auto"
./desktop-head-unit
```

不想自己编译的话，可以直接装 CI 打好的调试包：在 [Actions](https://github.com/PandaQuQ/MeiloX/actions/workflows/ci.yml) 里打开**要测的那张 PR 的分支**（比如浏览树在 `feature/aa-browse-tree`，不是 `feature/android-auto`）最新一次绿色的 **CI**，下载构件 `meilox-debug-<分支名>-<编号>`（`2d8e939` 之前的构建叫 `meilox-debug-<编号>`，不带分支名），解压后运行 `adb install -r <apk文件>`。构建号要和那张 PR 的最新绿色 CI 对上。`feature/android-auto` 分支上的构件（比如 `meilox-debug-12`，新命名下是 `meilox-debug-feature-android-auto-<编号>`）没有合进车机代码，包名也还是正式版的 `com.neoruaa.meilox`，装的时候会报和正式版冲突，装上了车机上也看不到。只有 `6cf9434` 及以后的构建才带 `.debug` 后缀，安装页显示的包名不是 `com.neoruaa.meilox.debug` 就是下错了。调试包的包名是 `com.neoruaa.meilox.debug`，桌面和车机上显示为「MeiloX Dev」，可以和正式版同时装，不用卸载正式版。调试包要单独登录一次，它和正式版的登录状态、下载、缓存是分开的。

截图给 UI 验收：在运行 DHU 的那个终端里输入 `day` 或 `night` 切换白天和夜间模式，再输入 `screenshot day.png` 或 `screenshot night.png` 存图。首页、媒体库里的歌单网格、一个歌单里的歌曲列表、正在播放页，这 4 个界面白天和夜间各截一张。

DHU 窗口打开后，在车机的应用列表里找到「MeiloX Dev」。每次改完代码重新 `installDebug`，然后在 DHU 里重新打开「MeiloX Dev」；如果车机上还是旧内容，就关掉 DHU 重开。

每次提交前至少走一遍：

- 首页分类能打开，每层都有封面和标题，驾驶状态下列表最多显示 6 行。
- 搜索（语音或键盘）能搜到歌曲，点结果直接开始播放。
- 在歌单、专辑、最近播放、搜索结果里点一首歌，队列里是整张列表，从点的那首开始播，不是只有这一首。
- 歌单和专辑在车机上显示为封面网格，不是一行一个的列表。
- 播放、暂停、上一首、下一首、进度条都和手机端同步。
- 手机端没登录时，车机上给出提示，而不是一片空白或者崩溃。

车机上找不到「MeiloX Dev」时按顺序查：

1. 手机桌面上有「MeiloX Dev」吗？没有，或者安装时报和正式版冲突，就是装错了包，要装 PR 分支上的调试包。
2. Android Auto 开发者设置里的「未知来源」开了吗？
3. Android Auto 设置 →「自定义启动器」里，MeiloX Dev 勾上了吗？
4. 还是没有，就把安装来源标成 Play 商店重装：有电脑用 `adb install -r -i com.android.vending <apk文件>`；没电脑用 InstallerX Revived（授权选 Shizuku 或 Root），把安装来源设成 `com.android.vending` 再装。新版 Android Auto 对侧载应用限制更严，只开「未知来源」不一定够。
5. 断开重连，或者强行停止 Android Auto 再进，DHU 的话就重启它。

App 日志用 `adb logcat --pid=$(adb shell pidof com.neoruaa.meilox.debug)` 看，DHU 自己的输出看运行它的那个终端。

## 歌词共享

已接入 [Lyricon Provider](https://tomakino.github.io/lyricon/zh-cn/developer/provider/)、[SuperLyricApi](https://github.com/HChenX/SuperLyricApi) 和 [ColorOS Live Lyrics Bridge](https://github.com/Andrea-lyz/ColorOS-Live-Lyrics-Bridge) 接口，用于共享歌词、逐字时间、翻译及播放状态。

「设置 → 歌词设置 → 歌词共享」中的「启用歌词共享」默认开启。

## 开源致谢

MeiloX 的界面、歌词和底层能力受以下项目启发或直接使用其开源组件，感谢所有贡献者：

- [Mei](https://github.com/ljyh223/Mei)：上游 Android 项目与基础能力；
- [MeloX](https://github.com/youshen2/MeloX)：iOS 版参考实现与产品方向；
- [Glasmio](https://github.com/NEORUAA/Glasmio)：高质量的 iOS 动画与界面库；
- [amll-ttml-db](https://github.com/Steve-xmh/amll-ttml-db)：高质量逐字歌词数据；
- [accompanist-lyrics-ui](https://github.com/6xingyv/accompanist-lyrics-ui)：歌词模型与渲染组件；
- [Lyricon](https://github.com/tomakino/lyricon)：词幕 Provider SDK；
- [SuperLyricApi](https://github.com/HChenX/SuperLyricApi)：歌词共享 SDK；
- [ColorOS Live Lyrics Bridge](https://github.com/Andrea-lyz/ColorOS-Live-Lyrics-Bridge)：ColorOS 锁屏歌词接口。

## 许可证与第三方声明

MeiloX 主体代码以 [GNU General Public License v3](LICENSE) 发布。MeiloX 是 Mei 的衍生项目，相关上游代码和参考实现仍受其原始版权与许可证约束；第三方库、模型、脚本、字体和视觉素材不因 MeiloX 使用 GPLv3 就自动转为 GPLv3。

重点声明如下：

- [Mei](https://github.com/ljyh223/Mei) 的上游代码遵循 Apache License 2.0；
- [MeloX](https://github.com/youshen2/MeloX) 的相关参考代码遵循其项目的 GPLv3 条款；
- [Glasmio](https://github.com/NEORUAA/Glasmio) 遵循 Apache License 2.0，其保留的第三方代码来源与署名见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)；
- [amll-ttml-db](https://github.com/Steve-xmh/amll-ttml-db) 与 [accompanist-lyrics-ui](https://github.com/6xingyv/accompanist-lyrics-ui) 遵循各自仓库公布的许可证和署名要求；
- BeatNet 模型、音频指纹运行时、ONNX Runtime、PV Tool 衍生内容及其它随项目分发的组件，遵循其各自的许可证、版权声明和再分发限制。

完整的来源、版权归属、许可证链接和特殊再分发要求请阅读 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)。其中 `res/font/sf_pro.ttf` 仅作为个人项目资源使用；请勿从构建产物中单独提取或再分发，公开发布构建版本前请重新核对 Apple 的字体许可条款。

## 软件界面预览

<table width="100%">
  <tr>
    <td width="25%"><img src="./screenshot/2026-11-16/player/Screenshot_2026-11-16-12-17-40-602_com.neoruaa.meilox.jpg" width="100%" alt="Player screenshot 1"></td>
    <td width="25%"><img src="./screenshot/2026-11-16/player/Screenshot_2026-11-16-12-20-48-527_com.neoruaa.meilox.jpg" width="100%" alt="Player screenshot 2"></td>
    <td width="25%"><img src="./screenshot/2026-11-16/player/Screenshot_2026-11-16-12-20-04-075_com.neoruaa.meilox.jpg" width="100%" alt="Player screenshot 3"></td>
    <td width="25%"><img src="./screenshot/2026-11-16/player/Screenshot_2026-11-16-12-22-45-066_com.neoruaa.meilox.jpg" width="100%" alt="Player screenshot 4"></td>
  </tr>
  <tr>
    <td colspan="3" width="75%"><img src="./screenshot/2026-11-16/ui/pad/Screenshot_2026-11-16-13-36-58-88_b4ebea482d4eb8966c92221d11addacb.jpg" width="100%" alt="Tablet player screenshot"></td>
    <td width="25%"><img src="./screenshot/2026-11-16/player/Screenshot_2026-11-16-12-25-00-174_com.neoruaa.meilox.jpg" width="100%" alt="Player screenshot 5"></td>
  </tr>
</table>

<table>
  <tr>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-11-52-19-696_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 1"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-11-53-11-793_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 2"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-11-55-37-127_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 3"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-00-51-927_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 4"></td>
  </tr>
  <tr>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-02-20-868_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 5"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-16-08-010_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 6"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-07-37-859_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 7"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-09-58-456_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 8"></td>
  </tr>
  <tr>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-04-02-421_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 9"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-11-54-815_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 10"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-13-27-264_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 11"></td>
    <td><img src="./screenshot/2026-11-16/ui/phone/Screenshot_2026-11-16-12-13-58-153_com.neoruaa.meilox.jpg" width="200" alt="Phone screenshot 12"></td>
  </tr>
</table>

<table>
  <tr>
    <td><img src="./screenshot/2026-11-16/ui/pad/Screenshot_2026-11-16-13-45-46-10_b4ebea482d4eb8966c92221d11addacb.jpg" width="320" alt="Tablet screenshot 1"></td>
    <td><img src="./screenshot/2026-11-16/ui/pad/Screenshot_2026-11-16-13-42-08-96_b4ebea482d4eb8966c92221d11addacb.jpg" width="320" alt="Tablet screenshot 2"></td>
  </tr>
  <tr>
    <td><img src="./screenshot/2026-11-16/ui/pad/Screenshot_2026-11-16-13-37-33-42_b4ebea482d4eb8966c92221d11addacb.jpg" width="320" alt="Tablet screenshot 3"></td>
    <td><img src="./screenshot/2026-11-16/ui/pad/Screenshot_2026-11-16-13-35-15-01_b4ebea482d4eb8966c92221d11addacb.jpg" width="320" alt="Tablet screenshot 4"></td>
  </tr>
</table>

## 从源码构建

使用 JDK 21 和 Android SDK 37.1。默认从同级 `../Glasmio` 构建最新源码：

```sh
git clone https://github.com/NEORUAA/Glasmio.git ../Glasmio
./gradlew :app:assembleDebug
```

需要使用最新已发布的 Maven 包时，可显式关闭源码替换：

```sh
./gradlew -Pglasmio.source=false -Pglasmio.version=latest.release :app:assembleDebug
```

Glasmio 的渲染器、导航视口绑定和 MiniPlayer 原生附件动画说明见
[Glasmio 集成文档](docs/glasmio-integration.md)。

## 免责声明

本项目仅用于学习、研究和个人使用。使用本项目访问各三方音源提供的服务时，请遵守当地法律法规、音乐服务条款及相关版权要求。项目维护者不对第三方服务的可用性、账号状态或音乐内容承担责任。

如果你发现侵权内容、许可证遗漏或不准确的第三方声明，欢迎通过 [Issues](https://github.com/NEORUAA/MeiloX/issues) 联系维护者。

<div align="center">

**Made with Jetpack Compose ♥ MeiloX**

</div>
