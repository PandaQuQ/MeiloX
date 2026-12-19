# MeiloX Android Auto 已知问题（Known Issues）

本文档记录 Android Auto 适配分支（`feature/android-auto`）中已确认但暂不阻塞当前功能里程碑的已知问题与排查基线。

## 1. 连车时手机后台发热（待后续排查）

- **状态**：已搁置，不阻塞当前里程碑（`#1` 浏览树、`#2` 车机歌词、`#3` `devRelease` 及后续搜索 / 语音点歌照常推进）；对照实验分支保留在 Draft PR `#4`（`feature/aa-phone-power-save`，commit `745f4ca`）。
- **现象**：手机连接 Android Auto 使用期间，后台持续发热。
- **已验证与排除项（2026-12-19）**：
  - **包型排查**：plain `app-debug.apk` 未开启 R8 优化且无 baseline profile，会导致不连车时列表 / 菜单也掉帧（约 20–30 fps）。已定规后续测试包一律使用开启 R8 的 `devRelease`（包名 `com.neoruaa.meilox.debug`，debug 签名）。
  - **A/B 实测（`745f4ca` `devRelease`）**：已测试跳过 `ColorOsLyricsPublisher` 纯文字更新时的 `getBitmap` 解码，并临时关闭 `SuperLyricPublisher.syncPlayback` 的 20ms 轮询；真机连车复测仍发热，说明上述两处并非唯一或主要发热源。
- **后续排查建议**：待当前功能里程碑收口后，在真机连车场景下使用 `simpleperf` / Android Studio CPU & Energy Profiler 采集热点线程、音频解码与 WakeLock 占用，再决定修复方案。
