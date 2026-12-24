### tips: 如果你常用该项目，推荐前往 [Pre-release](https://github.com/MeiloX/MeiloX/releases/tag/prerelease) 或 [Action](https://github.com/MeiloX/MeiloX/actions) 处下载最新滚动构建并开启 Beta 版检查更新
---

## 2.0.1 更新日志

> 以下更新按用户体验感知由明显到不明显排序

### ✨ 界面、导航与新功能
* feat: 外观设置新增「液态玻璃」实时预览页与弥散度调节，支持在多组样图上直观查看玻璃渲染效果 via @Inefy-03
* feat: 支持通过系统外链（`ACTION_VIEW`）与启动剪贴板识别直接打开网易云音乐歌曲、歌单、专辑及「一起听」邀请链接（可在通用设置中配置默认打开链接与剪贴板识别） #184 via @NanShanFish
* feat: 底部导航栏支持将搜索合并至导航栏，并将标签页显示开关与拖拽排序整合至同一设置入口 via @Inefy-03
* feat: 返回按钮新增历史栈菜单，长按可快速跳转到任意历史浏览页面 via @Inefy-03
* feat: 媒体库新增「关注歌手（艺人）」分类，独立突出展示「我喜欢的音乐」歌单，并将歌曲操作菜单中的收藏操作移至顶部更顺手位置 via @Inefy-03
* fix: 优化折叠屏展开态（近方形大屏）与平板布局适配，窗口形态变化时保留歌词与队列选中状态，播放器控制栏随面板宽度自适应 #178
* opt: 重新整理外观与歌词设置分组（主题色、动态流光模式等），统一开关样式、卡片分组、歌单列表排版、弹窗间距与横屏状态栏/底部导航栏适配 via @Inefy-03

### 🎵 播放、歌词与登录修复
* fix: 修复网易云短信登录风控校验、算力题求解与旧版 WebView 验证码兼容问题，新增运营商二次放号（8860）账号确认流程，对齐网易云登录环境与音源兼容性 #171 #181 via @Pimeng @NEORUAA
* feat: 全面升级多源歌词匹配、时间轴校验、批量 QQ 音乐歌词查询与最优歌词自动选择策略，大幅提升逐字与翻译歌词准确度
* fix: 修复网易云私有云盘歌曲无法获取歌词的问题，并支持拆分云盘中英双语歌词 #167 #169 via @fafafafaer
* fix: 修复蓝牙音频连接、恢复播放或切换输出路由后歌词进度不同步的问题 #174
* fix: 修复大歌单需等待全部页面加载完成才能随机播放的问题，现可即时随机起播并无缝合并后续分页 #180
* fix: 修复收藏状态在各页面不同步及 QQ 音乐收藏与横屏曲目识别异常，匹配音源播放失败时自动降级重试较低音质 #177 via @NEORUAA @Inefy-03
* fix: 修复遇到账号权限受限歌曲时的队列处理逻辑，优先尝试备用音源，无法播放时暂停并给出明确提示 #173
* fix: 修复部分缓存歌单或断网恢复后，从列表中间/末尾续播时队列错位的问题，并改进迷你播放器恢复加载状态展示 #172
* fix: 修复全屏播放器覆盖底层页面后偶发的页面触摸手势卡死问题 #151

### ⚡ 网络兼容与底层渲染优化
* fix: 移除多余的 DNS 解析 IP 过滤与 Fake-IP 特判，彻底修复 Clash / Mihomo / sing-box 等 IPv6 Fake-IP 代理环境下的音源请求失败问题 #162 via @fafafafaer @NEORUAA
* perf: 同步最新 Glasmio 组件并优化液态玻璃光学着色器复用、自适应玻璃绘制、弹窗重绘与 Compose 动画状态读取性能，修复菜单选中态同步与控件透镜采样问题 via @Inefy-03 @NEORUAA @Moriafly

### 🛠️ 依赖与构建维护
* chore: 升级 `compileSdk` 至 `37.2`，升级 Coil (`3.7.0`)、Capsule (`2.1.4`)、KSP (`2.3.15`)、Kotlin Reflect / Metadata JVM (`2.5.0`)、Lyrics UI (`2.0.1`)、QuickJS-kt (`1.1.3`)、Zoomable (`2.17.0`)、Zstd-JNI (`1.6.0-2`)、Compose Colorful Sliders (`1.3.0`) 等可升级依赖
* chore: 更新 GitHub Actions 构建工作流依赖版本，修复 Kotlin 2.5 单元测试字节码兼容性

## Contributors
* Members: @NEORUAA @Inefy-03
* @fafafafaer in https://github.com/MeiloX/MeiloX/pull/162 https://github.com/MeiloX/MeiloX/pull/167 https://github.com/MeiloX/MeiloX/pull/169
* @Pimeng made their first contribution in https://github.com/MeiloX/MeiloX/pull/181
* @NanShanFish made their first contribution in https://github.com/MeiloX/MeiloX/pull/184
* Upstream (Glasmio): @Moriafly in https://github.com/NEORUAA/Glasmio/pull/20

**Full Changelog**: https://github.com/MeiloX/MeiloX/compare/2.0.0...2.0.1
