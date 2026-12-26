# ViceHUD-TV (GameSub-TV)

<p align="center">
  <b>面向未越狱 PS5 + 安卓智能显示器的 GTA VI 补充中文字幕与四通道 HUD 增强方案（Android TV + PC 算力协同双模式）</b>
</p>

<p align="center">
  <b>简体中文</b> | <a href="README.en.md">English</a> ·
  <a href="https://github.com/vyouweiyou/ViceHUD-TV/releases">下载 Release</a> ·
  <a href="CHANGELOG.md">更新日志</a> ·
  <a href="https://github.com/vyouweiyou/ViceHUD-Native">已越狱 PS5 本机版 (ViceHUD-Native)</a>
</p>

---

## 简介与版本选择

**ViceHUD-TV** 将 PS5 视频信号直接输出到支持 Android 14 / TV 系统的显示器（已实机验证 **Redmi G Pro 32U 2026**），在显示器内部采集 48 kHz HDMI PCM 音频，通过声纹匹配实时叠加四通道中文字幕与原生风格 HUD，**无需越狱 PS5，也无需 HDMI 采集卡**。

| 维度 | ViceHUD-TV（本仓库，`v0.8.0`） | [ViceHUD-Native](https://github.com/vyouweiyou/ViceHUD-Native) |
| :--- | :--- | :--- |
| 适用主机 | **原版未越狱 PS5**（任意主机 HDMI 信号源） | 已越狱 PS5（需 ELF Payload 加载环境） |
| 音频来源 | 安卓显示器内部 HDMI PCM 音频采集 | 读取 PS5 游戏内部音频引擎事件与时钟 |
| 字幕同步 | 声纹指纹匹配（基于 Veyra `2026.12.7` 四库） | 游戏原生播放时钟（零声纹库） |
| 所需资源 | 约数 GB Veyra 四库音频指纹数据库 | 约 68 MB 压缩字幕索引 |
| 硬件依赖 | 支持 HDMI In 音频采集与 `TvView` / 悬浮窗的安卓显示器 | 普通显示器即可 |
| 运行模式 | 显示器本地独立 / 局域网 PC 算力协同双模式 | 100% PS5 本机纯离线 |

---

## 玩家快速上手

### 1. 下载显示器端 APK
前往 [Releases](https://github.com/vyouweiyou/ViceHUD-TV/releases) 下载最新版 **`ViceHUD-0.8.0-Veyra.apk`** 并安装到安卓显示器。

### 2. 准备 Veyra 四库数据（与程序版本独立管理）
本仓库**不包含**声纹与字幕数据库文件。请前往上游官方发行页下载并校验 **`localizationplus-db-2026.12.7`** 四库资源（电台、歌曲、NPC、警频）：
- 官方发行页：https://github.com/liusihang/Veyra-LocalizationPlus/releases/tag/localizationplus-db-2026.12.7
- 整理与目录校验脚本见 [prototype/veyra/stage.py](prototype/veyra/stage.py) 与 [docs/UPSTREAM_ANALYSIS.md](docs/UPSTREAM_ANALYSIS.md)。
- **本地独立模式**：将整理后的 `GameSub` 资源目录复制到显示器应用专属目录 `Android/data/local.gamesubtv.tifprobe/files/veyra/GameSub`。
- **PC 协同模式**：将整理后的 `GameSub` 资源目录放在 PC 端 `../GameSub-TV-Data/veyra-db/staged-2026.12.7/GameSub` 或 `%LOCALAPPDATA%\GameSub-TV\veyra-db\staged-2026.12.7\GameSub`。

### 3. 打开显示器端开始使用
1. 在显示器应用列表打开 **ViceHUD**，按提示授予录音与悬浮窗权限。
2. 选择 **HDMI 2 · PS5 · 实时字幕**（或 **HDMI 1 · 电脑 · 实时字幕**）；确认提示 **Veyra 四库已就绪** 即可开始游玩，按遥控器返回键随时退出。
3. 菜单内可切换 **PC 满血算力协同** / **显示器本地独立** 模式、调节对白/歌词位置与字号，或通过 ADB 导入自定义的 `hud-layout.json` 布局（自动避让 76%–86% 原生剧情对白保护区）。

---

## 设备与环境兼容性矩阵

| 设备 / 环境 | 系统版本 | 支持状态 | 说明 |
| :--- | :--- | :--- | :--- |
| **Redmi G Pro 32U 2026** | Android 14 (API 34, arm64-v8a) | ✅ 已实机验证 | `TvView` 直通 + HDMI 内部 48 kHz PCM 采集 + 四通道 Canvas HUD 全通 |
| 其他小米 / 红米系 Android TV 显示器 | Android 11–14 (arm64-v8a) | 🧪 实验性 | 需固件支持 `TvView` 与 HDMI In 内部音频路由，可用内置「HDMI 音频输入诊断」先行验证 |
| 第三方品牌 Android TV / 电视盒子 | Android 8.0+ (API 26+) | ⚠️ 未实机验证 | 若系统屏蔽第三方应用采集 HDMI 音频或禁止覆盖 HDMI 图层，需参考 [docs/DEVICE_REPORT.md](docs/DEVICE_REPORT.md) 做设备核验 |
| PC 协同服务端（Windows 10/11 x64） | Python 3.10+ | ✅ 已实机验证 | 支持局域网 TCP `37890` / UDP `37891` 自动发现与 USB `adb reverse` |

---

## 核心特性（v0.8.0）

- **PC 满血算力协同模式（推荐）**：显示器通过局域网或 USB `adb reverse` 实时推送 48 kHz 立体声 HDMI PCM 给 PC 端，PC 运行无降频 C++20 加速四库引擎并将 HUD 状态实时回传显示器，支持 UDP 自动发现免填 IP。
- **显示器本地独立模式**：不开电脑时，显示器内置 Chaquopy Python 3.10 + arm64 C++20 原生 DSP 库直接运行四库识别。
- **四通道原生 Canvas HUD**：左侧警务战术面板（状态机/分级着色/衣着双栏/长句滚动）、右侧连续滚动双语歌词（歌名/歌手/动效指示条）、底部 NPC 与电台节目字幕（原生剧情保护区裁让）。
- **内置诊断工具**：HDMI PCM 采样电平检查、36 秒四通道演示与 Veyra 数据库只读校验。

---

## 常见问题排查（FAQ）

1. **如何确认我的显示器能不能采到 HDMI 内部音频？**
   进入应用内 **「诊断与演示 → HW5 / HW6 音频输入诊断」**，播放游戏声音或参考音频，查看 14 秒 48 kHz PCM 采样报告中的峰值与 RMS 是否正常（非全零且路由为 HDMI）。
2. **PC 协同模式连不上显示器怎么办？**
   - Wi-Fi / 局域网：以管理员身份运行一次 [pc-server/allow_wifi_firewall.bat](pc-server/allow_wifi_firewall.bat) 放行 TCP `37890` 与 UDP `37891`，并确保 PC 与显示器在同一子网。
   - USB 直连：确认 ADB 已授权，运行 `adb reverse tcp:37890 tcp:37890`（`start_silent.vbs` 会尝试自动建立）。
3. **为什么要把 `upstream/` 排除在仓库之外？**
   上游 `Veyra-LocalizationPlus` 等仓库体积较大且各自独立维护，源码构建时按下方步骤拉取即可，避免重复分发。

---

## 开发者构建与 PC 服务端部署

### 1. 检出上游仓库并准备适配代码（构建 APK 与运行 PC 服务端均需此步）

`prototype/full/prepare.py` 会读取上游 `Veyra-LocalizationPlus` 的 Python 模块打补丁生成 `prototype/full/build/generated/upstream/python`，同时用 Android NDK 编译 arm64 加速库 `libgamesub_compat.so`：

```powershell
# 1. 克隆上游 Veyra-LocalizationPlus 到仓库根目录下的 upstream/
mkdir upstream
git clone https://github.com/liusihang/Veyra-LocalizationPlus.git upstream/Veyra-LocalizationPlus

# 2. 运行 prepare.py（必须通过 --ndk 指定 Android NDK 路径）
python prototype/full/prepare.py --ndk "C:\Path\To\Android\Sdk\ndk\27.2.12479018"
```

### 2. 运行 PC 满血算力协同服务端（前置条件）

在启动 `pc-server/start_server.bat` 前，请确认已完成以下 4 项准备：
1. 已执行上方步骤 1，生成 `prototype/full/build/generated/upstream/python`；
2. PC 已安装 Python 3.10+ 并安装依赖：`pip install numpy scipy`；
3. 已将整理好的 Veyra `2026.12.7` 数据库放到 `../GameSub-TV-Data/veyra-db/staged-2026.12.7/GameSub`（或 `%LOCALAPPDATA%\GameSub-TV\veyra-db\staged-2026.12.7\GameSub`）；
4. 已安装 MinGW-w64 `g++`（加入系统 `PATH` 或设置环境变量 `MINGW_GXX`），首次启动时 `gamesub_pc_server.py` 会自动编译 `pc-server/native/gamesub_compat.dll`。

随后双击 [pc-server/start_server.bat](pc-server/start_server.bat) 启动（静默后台运行用 [pc-server/start_silent.vbs](pc-server/start_silent.vbs)，停止用 [pc-server/stop_server.bat](pc-server/stop_server.bat)）。

### 3. 从源码编译 Android APK（Gradle + Chaquopy）

```powershell
cd prototype/full
gradle assembleDebug -PgameSubBuildPython="C:\Path\To\Python310\python.exe"
```

更多架构细节、设备调查与路线图见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)、[docs/DEVICE_REPORT.md](docs/DEVICE_REPORT.md)、[docs/UPSTREAM_ANALYSIS.md](docs/UPSTREAM_ANALYSIS.md) 与 [docs/ROADMAP.md](docs/ROADMAP.md)。

---

## 致谢与开源许可

- 核心音频指纹识别引擎与四库字幕数据源自开源项目 [Veyra-LocalizationPlus](https://github.com/liusihang/Veyra-LocalizationPlus)（GPL-3.0）。
- 小米/红米显示器系统特性调研与参考源自 [MiTV-Beekeeper-Tools](https://github.com/MiTV-Beekeeper/MiTV-Beekeeper-Tools)（GPL-3.0）、OBS-RadioSub（GPL-3.0）及社区开源工具。
- 本项目遵循 [**GNU General Public License v3.0**](LICENSE) 开源，仅供学习与技术交流使用。
