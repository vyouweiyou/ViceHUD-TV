# 上游源码调查

## 源码版本

2026-12-09 检出各仓库默认分支。下表的版本描述来自 `git describe --tags --always`，带有提交距离的描述表示当前检出位于标签之后。各仓库的目录名与表格一致。

| 仓库 | 分支及 commit | 标签或项目版本 |
| --- | --- | --- |
| [Veyra-LocalizationPlus](https://github.com/liusihang/Veyra-LocalizationPlus/tree/cd5995ed2ca9e785fccf71ce736155139cbef1e1) | `main` · `cd5995ed2ca9e785fccf71ce736155139cbef1e1` | `localizationplus-db-2026.12.7-82-gcd5995ed`，CMake 项目 2.2.5 |
| [OBS-RadioSub](https://github.com/liusihang/OBS-RadioSub/tree/541a8eb66edfe80ffef320c240a13b4000d156aa) | `main` · `541a8eb66edfe80ffef320c240a13b4000d156aa` | `v0.1.0-1-g541a8eb`，buildspec 0.1.0 |
| [MiTV-Beekeeper-Tools](https://github.com/Packeting1/MiTV-Beekeeper-Tools/tree/123a9bca7ec185d4ba12eecbe19f156897a4cfb6) | `main` · `123a9bca7ec185d4ba12eecbe19f156897a4cfb6` | `mitvmic-v2026.12.8-1-g123a9bc`，该标签针对 PC 客户端。模块 manifest 分别见下文 |
| [PiPupTransparent](https://github.com/my-ugly-code/PiPupTransparent/tree/ddff8e3a848a272485924a09c3d2041755ba9bd2) | `master` · `ddff8e3a848a272485924a09c3d2041755ba9bd2` | `v1.0-3-gddff8e3`，Gradle APK 版本为 0.1.5-beta |
| [Mimonitor_Toolbox](https://github.com/YiHoooong/Mimonitor_Toolbox/tree/d2e747607c43cca326d4d32c5dfcb1923f5ad914) | `master` · `d2e747607c43cca326d4d32c5dfcb1923f5ad914` | HEAD 正式标签 `v3.1.2` |

## Veyra 独立 HUD

在 Veyra 仓库中运行以下入口。打包只需要 Python 标准库，Qt 运行库由加载方提供。

```powershell
python scripts/gamesub/package_hud.py --output GameSub-HUD.zip
python scripts/gamesub/package_hud.py --with-backend --output GameSub-Modules.zip
```

`--stage` 可创建新的 UI staging 目录，`--preview-image` 可带入本地 JPEG。实测两类 ZIP 分别为 67 和 121 个文件，通过 ZIP CRC 检查并确认 QML 入口和附带 Python worker。显示包内容在 `GameSub/ui/`，附加后端为 `GameSub/app/gamesub/`。完整 HUD 包仍需 Qt 6.8+，程序使用 QtQuick 与 QtQuick.Layouts。包中没有 Python 运行库、原生识别库或生产数据库。

### Windows 离屏验证

- PySide6 Essentials 6.8.3 下，上游 `tests/qml/test_hud_custom_layout.py` 通过，五个模块覆盖七种视口状态，DPR 为 1。
- 原版 `tests/qml/test_video_hud_package.py` 预期 ZIP 有 7 个条目，实际是 67 个，新增内容包括字体和编辑器预览。用内存中的测试副本调整数量期望后，Windows 离屏软件后端抓图成功，尺寸为 1920×1080，但画面中心 alpha 为 255，透明像素断言失败。将该断言改为记录 alpha 后，其余 27 项通过，覆盖宿主加载、歌词、警频共存、清屏和卸载等逻辑。上游源码检出保持干净。
- 离屏结果确认了状态和布局逻辑。Qt Android 宿主透明合成及 HDMI 叠加继续作为设备验收项。

宿主入口 `qml/Veyra/VideoHudHost.qml` 读取独立 `Hud.qml` 并检查 `hudApiVersion = 1`，传入 `hudState`，监听 `hasContent`。Android 可复用以下文件，需自行提供 `active`、`caption`、`layout.videoRect/captionRect/fontPx`、语言及频道开关、歌词与警情快照、安全区、时钟和减少动画设置。详细字段见 `scripts/gamesub/HUD.md`。

以下相对路径以 `qml/Veyra/overlay/` 为根。

| 组件或资源 | 视觉行为与复用 |
| --- | --- |
| `Hud.qml`、`VideoOverlayLayer.qml` | 组合字幕、歌词、警频，按独立语言模式和开关渲染。同一区域的插播对白临时覆盖歌词，歌词时间轴继续。电台或有效歌曲可压制 NPC，警频独立 |
| `GameSubCaption.qml` 电台及播客 | 同属第一个通道。原版使用 Microsoft YaHei UI 400、主行 `#FAFAFA`、辅助行 `#E5E5E5`、描边 `#141418`、粉色前缀 `#F38DBD`。1080p 三档 24/27/32 px，辅行按 0.80 缩放，透明背景。支持中文优先、原文、双语 |
| `GameSubCaption.qml` NPC | 同组件及常规字重，前缀用淡黄 `#F7E6A5`，常规预设在原生对白区下方。双语受限时先省略辅助行。Android 以合法可用的 CJK 字体作为微软雅黑替代，从既有思源黑体 Regular 开始比对字宽及换行 |
| `RadioLyricsOverlay.qml` | 中文思源黑体、拉丁 Roboto Condensed，曲名用 Medium；普通档中文 30 px、英文 25 px、双语英文辅行 20 px 斜体。侧边栏约 360 px（1080p）并显示曲目信息，上下预设采用三句布局。侧边切换最长约 300 ms，上下约 380 ms；既有续读、前后句缩放及减少动画逻辑可复用 |
| `PoliceChannelOverlay.qml` | 简洁模式为警频字幕，详细模式增加通缉、情报、支援等卡片。思源黑体和 Roboto Condensed Medium，QML Canvas 绘制矢量符号，卡片与描边由 QML 绘制。角色色如调度 `#E9E0C6`、警员 `#91B6DF`、空中调度 `#7FC7D0`，警示红 `#ED2939`。包含入场移位、闪亮衰减、滚动和尺寸过渡，如 120 ms 入场、700 ms 高亮衰减的组件。字幕和警情卡可独立定位 |
| `fonts/` | `SourceHanSansSC-{Regular,Medium}.otf`、`RobotoCondensed-{Regular,Italic,Medium}.ttf`，随附对应 OFL 和说明。相对路径保持以供 QML FontLoader 使用 |
| `hud-layout-editor.html`、`hud-preview/` | 离线布局编辑器及 `bounds.js`、`dialogue`、`npc`、`lyrics`、`policeStatus`、`policeRadio` PNG 及变体。PNG 用于编辑器预览与视觉对照。可用 `scripts/gamesub/render_hud_editor_previews.py` 以 PySide6-Essentials 和 Pillow 生成，游戏截图为可选 JPEG |

`hud-layout.json` 用 schema `version: 1`，`modules` 以 `dialogue/npc/lyrics/policeStatus/policeRadio` 为键，条目为 `x/y/scale`，对白和 NPC 可带 `width`。坐标相对实际视频矩形，基准 1920×1080，缩放 0.5–2.0，默认宽度 1.0，宽度 0.5–1.5 且受边界约束。按 `src/ui/bridge/Subtitles.cpp` 的 `gameSubHudConfig()` 验证文件并传入 `hudState.customLayout`。该入口限制 16 KiB 并要求五个模块齐备。配置缺失或无效时用预设，常规字幕带投影规则见 `include/veyra/ui/GameSubLayout.h`。

## Browser Source 与 OBS 原生插件

Veyra 的 `scripts/gamesub/python/gamesub/web.py` 内嵌网页。worker 的 `_ObsView` 和 `_start_obs` 默认在 `127.0.0.1:8765` 启动 Python `ThreadingHTTPServer`，环境变量 `GAMESUB_OBS_PORT` 为 0 可关闭。浏览器 GET `/` 取透明页面，GET `/state` 取 UTF-8 JSON，`Cache-Control: no-store`。页面请求结束后 85 ms 再查，设置 800 ms 请求超时，失败清屏。服务端用单调时钟判断过期。

快照主字段为 `state/audio_id/source_text/translated_text/source_kind/is_radio`，另有 `caption_size/caption_position/caption_top/radio_label/podcast_label`，发布时可带 cue 起止秒、speaker、offset 和 `channels[]`。页面实际只读聚合文本及普通字幕样式，使用 `textContent` 渲染中文优先的两行和电台/播客前缀。即使 JSON 携带 channels，它也没有独立的歌词、警情或四通道布局渲染器。Android 直接复用网页样式时使用本地状态适配，桌面环回地址只对桌面本机有效。

OBS-RadioSub 是另一个桌面项目，`src/plugin-main.cpp` 注册 OBS 源，`src/radiosub-source.cpp` 通过 QProcess 启动 `backend/gamesub/obs_worker.py`，后者保留 VASR 帧和 stdout JSON 的思路。`src/caption.cpp` 和 OBS 源将字幕绘制成 RGBA 纹理，`CMakeLists.txt` 与 `buildspec.json` 绑定 OBS SDK 和 Qt。可参考其音频时间戳、worker 和字幕生命周期处理。Windows/macOS OBS 插件无法作为 Android APK 组件直接加载。

## GameSub 音频、字幕与数据库

- `src/ui/GameSubController.cpp` 通过 QProcess 启动 `veyra-worker`，把视频播放器侧 PCM 送给 `scripts/gamesub/python/gamesub/veyra_worker.py` 的 stdin。头为 32 字节 little-endian `<IIQqII`，依次为 magic `0x52534156`（字节串 `VASR`）、kind、epoch、单调播放时间微秒、payload 字节数、保留零值。帧为 CONFIG=1、RESET=2、AUDIO=3、QUIT=4、GAP=5，payload 上限 16,384 B。CONFIG 为 JSON，AUDIO 为 f32le，其他帧无 payload。
- `ready.protocol=1` 对应 16 kHz 单声道，`audio_protocols:[1,2]` 表示可协商 v2。v2 的 CONFIG 传 `protocol/sample_rate/channels/channel_mask/sample_format`，Veyra 通常送 48 kHz 交错 float32 PCM，支持 1–8 声道。以字节 credit 控制在途数据，epoch、RESET/GAP 和格式变化使旧窗口或结果失效。
- worker stdout 每行一个 JSON。控制事件包括 `ready/credit/resource_status/resource_error/resources_reloaded/error`。展示事件 `caption` 带 `source/translation/audio_id/source_kind/playout_us/valid_until_us`，可带 cue、speaker 和逐路 `channels[]`。它的顶层字段名不同于浏览器 `/state`。独立 `music` 事件的快照含曲名、歌手、当前索引及最多三条 cue，`police` 事件带 `status`。宿主根据 `epoch/offset_ms/npc_mode_revision`、时钟和有效期接受或清除，映射成 QML 的 camelCase 状态。可参考 `src/ui/GameSubSubtitlePolicy.h`、`scripts/gamesub/tests/test_veyra_worker.py` 和 `test_veyra_obs.py`。
- `src/ui/GameSubPaths.h`、`GameSubDatabase.h` 和 controller 在存在资源清单时走 `--resources GameSub/resources.json --language zh-Hans veyra-worker`，否则走 legacy 单库。资源示例 `scripts/gamesub/resources.example.json` 提供 radio、npc、music、police_unified 的独立数据库、字幕语言映射、索引和配置路径。路径按 manifest 目录解析，`resources.py` 选择语言及清单声明的 fallback，检查独立字幕库 `subtitle_cue(audio_id,a,b,src,zh,speaker)` 和 `meta` 中一致的 `resource_id/audio_revision`，按只读模式打开数据库。NPC 可带会话目录，警情可带独立 metadata，compact 可带索引，警频可带按轨索引及模板。
- `veyra_worker.py` 约每秒检查 manifest 变化，按资源签名重载变更模块。发布应先落地版本化资源，再原子替换 manifest。部分模块错误以事件报告，所有模块不可用时失败。数据库与已知录音指纹绑定，本阶段未核实有覆盖目标 GTA6 场景的匹配资源。原型使用自写字幕。

## Python 与 C++ 移植边界

| 模块 | 依赖与可移植性 |
| --- | --- |
| `scripts/gamesub/python/gamesub/` | Python 负责编排、PCM 缓冲、音频时间轴、SQLite、字幕调度和后端选择。依赖清单列 NumPy、SciPy、SoundFile、sounddevice、srt、webvtt-py、psutil，以及 Windows 条件 PyAudioWPatch。特定路径另有 Numba 或音频解码依赖。Windows WASAPI/PortAudio 采集和现有桌面 runtime 需用 Android 音频 API 或已验证的外部音源替代 |
| `scripts/gamesub/native/compat/` | `gamesub_compat` 提供候选检索、峰值配对、NPC SQLite/C ABI。桥接是 `native_compat.py`、`npc_native.py` 的 ctypes 加载，NPC 原生路径依赖解析对应 SQLite 动态符号。Linux/macOS/Windows 现有共享库不可直接装入 Android；NDK 重编后需验证 ABI、Bionic、SQLite 分发方式与内存映射。逐 backend 检查缺库时的降级或报错分支 |
| `scripts/gamesub/native/stream/` | `gs_stream_native` 为独立 C++20 增量指纹、滚动投票和只读索引，`stream_native.py` 用 ctypes，索引读 GSSTRM02/03。可作为未来 NDK/JNI 候选，先验证 ABI 和吞吐，再处理 Python 编排替代 |
| `qml/Veyra/overlay/` 和 browser HTML | 可作为 Android Qt Quick 与 WebView 的独立输入，分别需要宿主状态、字体和透明视图适配。可复用开放字体、布局规则与编辑器资源 |
| Veyra 桌面宿主 | `GameSubController`、VideoHudHost 和桌面播放器集成可参考，视频捕获、D3D/Windows 图形链路及直接打包桌面程序不适用于普通 Android APK |

## MiTV-Beekeeper-Tools

源码根为 `modules/xposed/src/`，构建入口 `modules/xposed/build.py`，目标范围由各模块 `scope.txt` 声明。下表的版本来自各模块 manifest。

| 模块 | 源码与实现 | 对普通 APK 的意义 |
| --- | --- | --- |
| MicStream 2026.11.27 | `mic-stream/src/com/beekeeper/micstream/{HookEntry,SettingsUi,MicServer,Keys,Pairs}.java`。设置注入及服务逻辑在小米相关进程运行。MicServer 用 `AudioRecord(MediaRecorder.AudioSource.MIC)` 采 48 kHz 单声道 PCM16，认证后 TCP 输出 `TVMC`、大端 32 位采样率、两个字节声道数与位深，随后写 PCM。连接许可弹窗用 `TYPE_APPLICATION_OVERLAY`，客户端解析可查 `pc/MiTvMic/windows/Protocol.cs` | 可参考常规 AudioRecord 参数、音频本地处理和停止流程。音源是麦克风，其授权弹窗和录音都无法证明普通应用拿到 HDMI PCM |
| GameMenu 2026.11.15 | `game-menu/src/com/beekeeper/gamemenu/{GameTab,HookEntry}.java`。在 Xiaomi Settings 和 TV Player 的进程内集成游戏设置标签，复用 MIUI 按钮、焦点和菜单生命周期，关联 `ExternalSourceActivity` | 可参考遥控器焦点设计。实际标签通过 Hook、反射和私有控件实现，无法作为独立 APK UI 直接复用 |
| CastPip 2026.11.15 | `cast-pip/src/com/beekeeper/castpip/HookEntry.java`。涉及 smartshare 投屏 Activity、厂商 PiP 入口和 TV Player 生命周期。注释解释全屏投屏页可能让 HDMI 的 TvView Surface 销毁，模块在厂商进程维持或恢复显示路径 | 给出同类固件上 HDMI 平面与 Activity 生命周期相互影响的证据。私有 PiP 路径与标准应用悬浮窗是不同的能力 |

上述三个模块的 APK 为 Xposed 交付物。项目原型以普通 Android API 验证。

## PiPupTransparent 与 Mimonitor_Toolbox

- PiPupTransparent 的 `app/src/main/java/nl/rogro82/pipup/PiPupService.kt` 在 API 26+ 用 `TYPE_APPLICATION_OVERLAY` 和 `FLAG_NOT_FOCUSABLE`，`PopupView.kt` 创建透明 WebView，可参考窗口放置和清理。其旧 target SDK 为 28，窗口未采用本项目所需的完整穿透策略，原有网络、JavaScript、HTTP 配置也超出本地原型需要。源码可读，复用前还需核对该分支源码的授权来源。
- Mimonitor_Toolbox 面向 Redmi G Pro 27U 2026。可阅读 `mimonitor_toolbox/adb.py` 的桌面 ADB 封装，以及 `macos/Sources/MimonitorToolbox/Platform/HUDWindow.swift` 的 macOS HUD。桌面窗口和厂商控制命令无法证明 32U 当前固件的 Android 叠加能力。
- Veyra、OBS-RadioSub、MiTV-Beekeeper-Tools 根目录均提供 GPLv3 许可证文本。字体随各自 OFL。实际复用以对应文件、第三方声明和资源来源为准，尤其注意游戏数据库、截图和字体的来源。PiPupTransparent、Mimonitor_Toolbox 的当前检出未发现仓库级 LICENSE 文件，报告仅以其公开实现作为研究参考。

## Android 离线副屏参考

`cuicui-V5/gtavi-radio-zh-android` 固定参考提交为 `aebb336a1c861ae8b3102ae3d60abc594243a63c`，Gradle 应用版本为 1.1.1。它在手机本机录音、识别和显示，在 NDK 中编译 C++20 `gamesub_engine`，支持 `arm64-v8a` 和 `armeabi-v7a`。手机默认用麦克风，因此能证明 Android 原生识别这条路线有现成实现。GameSub-TV 已验证从 Redmi 直接读取 HDMI 双声道 PCM，可单独适配数字音频入口，现有 TvView 和 Canvas HUD 仍负责视频及字幕显示。 [仓库与开发手册](https://github.com/cuicui-V5/gtavi-radio-zh-android/blob/aebb336a1c861ae8b3102ae3d60abc594243a63c/DEV_GUIDE.md)

- `app/src/main/cpp/CMakeLists.txt` 定义 NDK 引擎及宿主测试目标。Kotlin `engine/NativeEngine.kt` 暴露 `nativeCreateSessionEx`、`nativePushInterleavedPcm16` 和 `nativeStep`，`audio/RecognitionController.kt` 把采音送进 JNI 并根据识别位置查询字幕。其手机界面与 GameSub-TV 的 HDMI 窗口不同，需单独适配。
- 基础库为电台、音乐和 NPC，使用 `GSFPIDX1` 指纹索引与 `subtitles.sqlite`。警频由额外的 `police_pack.zip` 提供。直接接入前核查资源来源、数据库版本和导入路径，避免将 Android 包索引与 Veyra 桌面 worker 的索引混用。
- Redmi 的 ABI/API 满足这个项目声明的基础条件，尚未验证同时运行 TvView、Canvas 与识别引擎的性能。优先用一个基础库，在 Redmi 上对同段已知录音比较原始输入和 HDMI 输入的命中率、延迟与资源使用。GitHub 未报告此仓库的项目级许可证，固定提交中亦未找到根目录 LICENSE，直接并入它的代码前需核对授权。 [固定提交](https://github.com/cuicui-V5/gtavi-radio-zh-android/tree/aebb336a1c861ae8b3102ae3d60abc594243a63c)
## Veyra 四库跟进

2026-12-09 核对上游公开发行。音频库独立发行版为 `localizationplus-db-2026.12.7`。`main` 当时指向 `553cadef8eadd8aa35069e4ef646fe1eb84da1ce`，其相对本地 `cd5995ed2ca9e785fccf71ce736155139cbef1e1` 的九个提交只更改文档。音频库发行标签指向 `e6bb4039e89716bda62d3627766b3d23392968ad`。[数据库发行](https://github.com/liusihang/Veyra-LocalizationPlus/releases/tag/localizationplus-db-2026.12.7) · [源码提交](https://github.com/liusihang/Veyra-LocalizationPlus/commit/553cadef8eadd8aa35069e4ef646fe1eb84da1ce)

| 通道 | 发行清单中的资源修订 | 索引和数据库入口 |
| --- | --- | --- |
| 电台和播客 | `2026-12-07-snapmatic-mix-v1` | `radio/postings.index.json`、`radio/tracks.sqlite`、`radio/subtitles.zh-{Hans,Hant}.sqlite` |
| 歌曲 | `2026-12-05-csv-polish-v2-zh-Hans-zh-Hant` | `music/postings.index.json`、`music/tracks.sqlite`、`music/subtitles.zh-{Hans,Hant}.sqlite` |
| NPC | `2026-12-05-street-dogwalker-v5-packed-v1` | `npc/npc.postings.index.json`、`npc/fingerprints.sqlite`、`npc/subtitles.zh-Hans.sqlite`、`npc/conversations.json` |
| 警频 | `ee1740748603203501742270f54bf848a3fbe18891996f82ebd0c83d55356d97` | `police/unified.postings.index.json`、`police/unified.track-postings.index.json`、`police/unified.tracks.sqlite`、`police/unified.subtitles.zh-Hans.sqlite`、`police/police-metadata.sqlite`、DCT 和频谱模板 |

四 ZIP 合计 2,173,654,719 字节。`prototype/veyra/2026.12.7.json` 记录官方 SHA-256。先校验四包再解包到一个新目录。警频 ZIP 包含 `.distribution/recipe.json` 和整个发行的资源清单，上游预处理工具校验并还原警频候选索引、按音轨索引、SQLite 和运行清单。预处理需 Python 3.11+、NumPy、Numba 和 zstandard。实测合并与预处理成功，产生 `prepare-ready.txt`。合并目录占 6.99 GiB，去除仅供开发机还原的 `.distribution/` 后约 6.23 GiB。

```powershell
$veyraCache = "$env:LOCALAPPDATA/GameSub-TV/veyra-db"
python -B prototype/veyra/stage.py --cache "$veyraCache/2026.12.7" --download --stage "$veyraCache/staged-2026.12.7"
python -B upstream/Veyra-LocalizationPlus/scripts/gamesub/python/gamesub/prepare_resources.py "$veyraCache/staged-2026.12.7/GameSub"
```

电台、歌曲和 NPC 使用 `packed32` 倒排 `*.npy`，查询签名 `[1, 11025, 70, 512, 256]`，其 `frame_bits` 分别为 19、15 和 10。可优先复用 `python/gamesub/compact_postings.py` 的数据契约和 `native/compat/` 的候选投票、峰值处理。发行包的索引格式与 `GSSTRM02/03`、参考 Android APK 的 `GSFPIDX1` 均不同。

独立中文翻译发行 `v1.0.0` 的索引中，电台、歌曲和 NPC 的 `audio_revision` 与本批音轨库匹配。警频翻译包绑定 `53b9d0a…`，本批警频音轨和内置简中字幕均为 `ee17407…`。本次四库都使用随包中文，未来切换独立翻译包时按通道校验版本和覆盖范围。[独立字幕发行](https://github.com/liusihang/GTAVI-LocalizationPlus-Translations/releases/tag/v1.0.0) · [字幕规范](https://github.com/liusihang/GTAVI-LocalizationPlus-Translations/blob/main/SPEC.md)
