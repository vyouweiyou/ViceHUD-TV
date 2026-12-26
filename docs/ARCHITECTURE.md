# 架构与最小原型

## 视频与字幕链路

```text
PS5 ── HDMI ──► 显示器 HDMI 输入及原厂 HDR/MEMC 处理 ──► 面板
                                                         ▲
本地定时用例 ──► HUD 状态 ──► Android 透明悬浮窗 ───────┘
后续经验证的音频源 ──► 独立 GameSub 进程 ──► 字幕状态适配器
```

图中合成位置表示待验证的设备行为。厂商可用独立 HDMI 硬件平面，也可在特定模式限制应用悬浮窗。即使 HDMI 信号协商保持原样，显示器也可能因合成切换 MEMC、HDR 或延迟模式。渲染器替换无法解决窗口层级受限的问题。

## 渲染方式

| 方案 | 可复用部分 | 适配和验证成本 | 用途 |
| --- | --- | --- | --- |
| Android 原生 Canvas | Veyra 的颜色、位置和字体文件，普通字幕的基本排版规则 | 普通字幕实现小。完整复现多语排版、歌词滚动及警情动画需要另写渲染和时间逻辑 | 首个覆盖探针采用 Canvas。后续保持 Android 原生实现 |
| Qt Quick | 五个原版 QML 文件、完整警频与歌词组件、既有字体和布局合同 | 需按 ABI 打包 Qt 6.8+ 的 Core/Gui/Qml/Quick、QtQuick.Layouts 和 Android 图形插件。要验证可嵌入的透明视图能否由悬浮窗 Service 持有、Android 图形后端、字体度量、DPR 和合成表现 | 保留为源码复用和视觉对照方案 |
| WebView | 从 Veyra `web.py` 提取透明 HTML/CSS/JS，再替换数据读取。也可使用离线布局编辑器作桌面辅助工具 | 需 TV 固件有可用 WebView provider，核对 CSS、字体回退、ResizeObserver 和请求超时接口。要在网页重做原版歌词、警情以及布局仲裁才可达到相同效果 | 普通双行字幕降级路径 |

三者都要通过同一个 Android 窗口准入测试。WebView 若采用本地资源，使用 `WebViewAssetLoader` 载入随包内容，页面只接收经过校验的字幕值，使用 `textContent` 更新。原型用本地定时演示，安装包无需网络。Qt 验证先用透明静态 QML 和独立 demo 状态，再加载原版 `Hud.qml`。`QtQuickView` 有嵌入 Android 布局的公开 API，可用 CMake 验证，但其 Service 宿主和窗口 alpha 需要单独测试。 [Android 本地 WebView 内容](https://developer.android.com/develop/ui/views/layout/webapps/load-local-content) · [QtQuickView](https://doc.qt.io/qt-6/qtquick/android/org/qtproject/qt/android/QtQuickView.html)

## 普通 APK 设计

| 部件 | 行为 |
| --- | --- |
| TV 启动 Activity | 遥控器可操作的「检查权限」「开始测试」「停止 HUD」。API 26 为初定最低版本。根据设备和构建工具链确定 target SDK，验证前台服务、通知及授权 UI 在该版本上的行为 |
| 授权 | 声明 `SYSTEM_ALERT_WINDOW`。由用户打开 `ACTION_MANAGE_OVERLAY_PERMISSION` 并在系统界面授权，返回时重查 `Settings.canDrawOverlays()`。固件没有可用授权入口或拒绝授权时停止测试 |
| 窗口 | 单一 `TYPE_APPLICATION_OVERLAY`，`PixelFormat.TRANSLUCENT`，`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`。原生 View 透明画布上只绘制字幕区域，避免背景填充。首测把窗口物理范围限于底部字幕带 |
| 生命周期 | 用户在 Activity 前台启动会话。若需要在返回 HDMI 后持续运行，使用符合设备 Android 版本及 target SDK 的前台服务和可见通知。停止动作、超时、权限丢失、添加窗口失败、服务退出都清除定时器并移除窗口。测试初始设为 90 秒 |
| 关闭 | 控制 Activity 的停止按钮与通知动作可手动关闭。若电视没有可操作的通知界面，用遥控器返回应用启动页并打开控制 Activity，验证其可达性。HUD 本体只读展示 |
| 数据 | 第一轮用自写 UTF-8 短句、双语长句、清屏、超时和异常清理。后续 QML 样例再加入电台、播客、NPC、歌词和警频卡状态，以本地单调时钟驱动 |

API 31+ 还需处理遮挡触摸策略。透明像素和 `FLAG_NOT_TOUCHABLE` 无法单独保证穿透。初测将唯一应用悬浮窗的 `LayoutParams.alpha` 控制在 `InputManager.getMaximumObscuringOpacityForTouch()` 返回的阈值以内，记录对文字亮度的影响。完整 Qt HUD 若扩大窗口仍需重测。遥控器、手柄及 HDMI-CEC 另做实际按键验证。 [窗口类型与输入规则](https://developer.android.com/reference/android/view/WindowManager.LayoutParams) · [系统悬浮窗授权](https://developer.android.com/reference/android/provider/Settings)

设备现已确认为 API 34，Android 界面为 1920×1080、320 dpi。几何计算以窗口实际像素边界为输入，使用同一个 1920×1080 基准，避免 Android dp 和 Veyra 缩放各乘一次。以 target SDK 34 或更高构建时，前台 Service 须声明与其功能相符的类型及权限。持续 HUD 可验证 `specialUse`，在 manifest 中说明用户启动的跨界面字幕会话，并从可见 Activity 启动。设备上的通知操作和服务存活仍需实测。 [设备报告](DEVICE_REPORT.md) · [Android 前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types#special-use)

## 状态与坐标

Android 宿主将测试数据转换成 Veyra `hudApiVersion = 1` 的 `hudState`。整个窗口以 Android 当前输出的逻辑坐标绘制，宿主提供经过校准的 `videoRect` 和安全区。对 HDMI UI 与实际信号分辨率不同的情况，先用 16:9 基准四角及中心定位验证缩放，再导入 `hud-layout.json` 的归一化模块坐标。遇到缩放、过扫描或黑边时以可见视频矩形定位。

后续若采用桌面 Python/C++ 工作进程，适配器负责协议版本、序号或 epoch、来源切换、字幕失效及本地时钟转换。跨设备时不得直接比较两台机器的单调时间戳，先使用本地映射或接收时剩余 TTL。断流、重复包和旧会话事件均需有清除策略。原型阶段不需要数据库、麦克风权限或 PS5 上的软件。

## Android 四通道演示

运行入口位于 `prototype/tif/TvViewActivity.java`。视频由已验证的 TvView 路径播放，HUD 用不可聚焦、不可触摸的透明应用内 `PopupWindow`。绘制使用以 1920×1080 为基准的 Canvas，内容在实际 View 内等比居中。该实现沿用设备已验证的 16:9 窗口几何，其他比例的 HDMI 实际可见区仍需校准。

| Android 源码 | 上游对应与实现 |
| --- | --- |
| `HudGeometry.java`、`HudLayout.java` | 翻译 `GameSubLayout.h` 和 `VideoOverlayLayer.qml` 的位置预设、参考尺寸及版本 1 JSON 校验。对导入布局还保留中央的原生对白区，空间不足时丢弃不能安全放置的内容 |
| `HudView.java`、`HudText.java` | Canvas 电台／播客、NPC、三句歌词、行滚动、歌词侧栏标题与 180 ms 指示条。优先译文，语言可回退。电台或歌曲隐藏 NPC，水平歌词与播报重叠时暂停显示，歌曲时间轴继续 |
| `HudPolice.java`、`HudPoliceIcons.java`、`HudPoliceAppearance.java` | 对照 `PoliceChannelOverlay.qml` 移植角色徽标、状态图标、角色配色、左右镜像、状态标题、支援标签、嫌疑人双栏与衣着颜色。较新的分体衣着覆盖旧的全身套装。警频长句使用单行滚动，减少动效时切换静态分页。警情复杂转场仍待对照 |
| `HudDemo.java` | 以 Veyra HUD v1 的 `caption.channels`、`music.cues` 和 `policeStatus` 形状发送 36 秒合成样例。真实识别数据的来源、跨设备时钟和过期处理未接入 |
| APK `assets/fonts/` | 与上游逐字节一致的思源黑体 SC、Roboto Condensed 及各自 OFL。桌面对白使用的微软雅黑在 Android 以思源黑体替代 |

默认外置对白区为 87.2%–95%。单语与双语遵循同一位置预设。双语空间不足时优先显示译文。保护区依据 Veyra 的 PS5 字幕预览位置，按画面比例留出 76%–86% 及安全间隔。它采用静态几何，未检测游戏文本。如果游戏把原生字幕放到此区域之外，可切换顶部或上方预设，或导入 Veyra 编辑器导出的布局。

## HDMI 验收

同一 HDMI 口和同一场景执行 HUD 关闭、开启、再关闭的对照。使用显示器信号信息和 PS5 视频输出信息记录模式，比较 3840×2160、实际刷新率、HDR 状态以及该模式下原有的 VRR/ALLM（若开启）。在原有支持 MEMC 的设置与内容下确认模式和实际运动表现，菜单仍显示原值只能作为旁证。遥控器、PS5 手柄与现有 CEC 操作逐项复测。重复切入 HDMI、切换其他源、HDR 模式切换、关闭和超时清除。肉眼与系统信息用于首轮筛查，若要声称输入延迟不变，须用同条件外部高速拍摄或等效方法对照。系统截图可辅助确认 Android 图层，HDMI 实际可见性以面板观察为准。
## 显示器本地识别路径

游戏时由显示器读取 HDMI 的 48 kHz、双声道 PCM，并在应用内识别、查库和渲染。开发机用于构建、校验 Veyra 发行 ZIP、还原警频资源与对照上游 worker。APK 与资源分开更新，资源按版本目录准备，准备完毕后再用于识别。

`VeyraResourceCheck` 读取应用专属目录 `files/veyra/GameSub` 的上游清单、索引描述和 SQLite，核对音轨与简中字幕数据库内的 `audio_revision`。`VeyraLiveSession` 复用 `HdmiPcmCheck` 采集已确认路由的 PCM，写入六秒内存环形缓冲区。识别分为歌曲、电台与 NPC、警频三个工作线程。电台和 NPC 共享短窗特征，警频使用宽计数和宽偏移的 packed32 索引。`VeyraLandmarks` 移植 audfprint 特征提取。匹配器校验索引与音轨 SQLite 的 SHA-256 绑定，连续两次一致才确认音轨并投影实时字幕。退出或 HDMI 路由变化停止采集。

警频的本地角色和字幕选择来自 Veyra 资源的元数据与别名表。`project_police.py` 用 Veyra Python reducer 构建逐条已审核报告的警情卡数据，Android 合并独立报告并按播放时钟计时。依赖历史语境的组合规则、模板识别和 NPC 对话补全还需单独移植。参见 [四库版本](UPSTREAM_ANALYSIS.md#veyra-四库跟进)。

## 0.5.0 原版识别后端

`prototype/full` 构建含原版 Python 后端的 ARM64 APK。Android 提供已确认路由的 HDMI PCM、单调播放时间、退出时停止采集和原生 HUD。Python 侧运行 Veyra 的 `_Stream`、`MultiEngine`、NPC `completion`、警频 `LegacyPoliceProvider` 与 `SequenceChannel`。警频仍使用官方 DCT、频谱模板、按音轨索引和完整元数据，由原版 `PoliceState` 做跨通报归并。进程内调度使用原版候选提供器，代替 Windows 上独立运行的候选子进程。

Android 版将警频校验器的百万条音轨目录改用 SQLite 索引和有界缓存，候选评分、模板验证、字幕选择与上下文规则仍由上游执行。Gradle 版在清单中选择原版后端。资源或本机库加载失败时显示错误。构建生成物保留对应的 Veyra 许可。资源需包含广播与歌曲、NPC、警频的完整 `resources.json` 路径集合，包含 `npc/conversations.json`、警频两组模板以及 `unified.track-postings.*`。

Android 默认使用 Veyra 自带的标准警频扫描频率，同时运行警频序列模式 2。音频以 100 ms 块从 Android 传给原版 worker，丢弃过期队列后显式发送间断。四库加载后才启动采集，避免库初始化争抢采集和播放线程。电台、歌曲和 NPC 使用 Veyra 已做过哈希等价验证的原生峰值处理。

完整 APK 的开发机依赖为 JDK 17、Gradle 8.10.2、AGP 8.7.3、Android SDK 34、NDK r27c 与 CPython 3.10。先运行 `python -B prototype/full/prepare.py --ndk <NDK>`，再设置 `ANDROID_HOME` 和 `JAVA_HOME`，运行 `gradle -p prototype/full assembleDebug -PgameSubBuildPython=<Python3.10路径> -PgameSubSigningKey=<既有签名密钥>`。资源校验和 Android 预置流程见 [上游调查](UPSTREAM_ANALYSIS.md#veyra-四库跟进)。
