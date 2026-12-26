# ViceHUD-TV (GameSub-TV)

> **PS5 直连安卓智能显示器（HDMI 实时画面）的 GTA VI 补充中文字幕与四通道 HUD 插件（Android TV + PC 算力协同双模式）**
>
> 面向**未越狱 PS5** 玩家：PS5 视频直接输出到 Redmi G Pro 32U 2026 等运行 Android 14 / TV 系统的显示器，显示器本地采集 HDMI PCM 音频，通过声纹识别实时叠加中文字幕与原生风格 HUD（支持显示器本地独立模式与局域网 PC 满血算力协同模式）。

> 💡 **如果你使用的是已越狱 PS5**：强烈推荐姐妹项目 [**ViceHUD-Native**](https://github.com/vyouweiyou/ViceHUD-Native)——纯 PS5 本机离线事件驱动方案，无需安卓显示器、无需声纹库（整包仅 ~68 MB）、直接在 PS5 4K 原生舞台渲染，延迟更低且带游戏内手柄设置面板。

---

## 两个版本如何选择？

| 维度 | ViceHUD-TV（本仓库，`v0.8.0`） | [ViceHUD-Native](https://github.com/vyouweiyou/ViceHUD-Native) |
| :--- | :--- | :--- |
| 适用主机 | **原版未越狱 PS5**（任意主机 HDMI 信号源） | 已越狱 PS5（需 ELF Payload 加载环境） |
| 音频来源 | 安卓显示器内部 HDMI PCM 音频采集 | 读取 PS5 游戏内部音频引擎事件与时钟 |
| 字幕同步 | 声纹指纹匹配（基于 Veyra 2026.12.7 四库） | 游戏原生播放时钟（零声纹库） |
| 所需资源 | 约数 GB Veyra 四库音频指纹数据库 | 约 68 MB 压缩字幕索引 |
| 硬件依赖 | 支持 HDMI In 音频采集与 `TvView` / 悬浮窗的安卓显示器（已验证 Redmi G Pro 32U 2026） | 普通显示器即可 |
| 运行模式 | 显示器本地独立 / 局域网 PC 算力协同双模式 | 100% PS5 本机纯离线 |

---

## 核心特性（ViceHUD `v0.8.0`）

- **双运行模式自由切换**：
  - **PC 满血算力协同模式（推荐）**：显示器通过局域网 TCP（端口 `37890`）或 USB `adb reverse` 将 48 kHz 立体声 HDMI PCM 实时流式推送给 PC 端 [gamesub_pc_server.py](pc-server/gamesub_pc_server.py)，PC 运行无降频满血 C++20 加速四库识别并将 HUD 状态实时回传显示器；支持 UDP 广播（端口 `37891`）自动发现 PC，无需手动输 IP。
  - **显示器本地独立模式**：不开电脑时，显示器内置 Chaquopy + arm64 C++20 原生 DSP 引擎直接读取显示器本机存储的 Veyra 四库数据库运行识别。
- **四通道原生 Canvas HUD**：
  - **左侧警务战术面板**：覆盖警用无线电与调度，含事件状态机、分级着色、衣着/车辆双栏与长句滚动。
  - **右侧连续滚动双语歌词**：平滑滚动歌词、歌名/歌手与动态均衡指示条，可调字号与位置。
  - **底部对白与电台字幕**：NPC 路人对话、电台 DJ / 脱口秀节目；内置原生剧情对白保护区自动避让（画面高度 76%–86%），支持导入 `hud-layout.json` 自定义布局。
- **HDMI 直通 + 音频诊断工具**：内置 HDMI PCM 采样诊断、36 秒四通道演示与 Veyra 数据库完整性检查。

---

## 目录结构

```text
ViceHUD-TV/
├── prototype/
│   ├── tif/              # Android TV 主应用（TvViewActivity、四通道 HUD、PC 协同客户端、HDMI PCM 采集）
│   ├── full/             # Gradle + Chaquopy 构建配置、Veyra 适配补丁与 arm64/x64 C++20 原生加速库
│   │   └── native/       # compat_fast.cpp, gs_dsp.cpp, npc_votes_fast.cpp
│   ├── src/              # 第一阶段悬浮窗探针源码
│   ├── veyra/            # Veyra 2026.12.7 数据集清单与整理脚本
│   └── tests/            # HUD 几何布局单元测试
├── pc-server/            # Windows PC 满血算力协同服务端（TCP 37890 + UDP 37891 自动发现 + 静默自启脚本）
├── docs/                 # 架构分析、设备调查报告、上游仓库调研与路线图
│   ├── ARCHITECTURE.md
│   ├── DEVICE_REPORT.md
│   ├── UPSTREAM_ANALYSIS.md
│   └── ROADMAP.md
└── LICENSE               # GNU General Public License v3.0
```

---

## 使用说明（快速上手）

### 1. 准备 Veyra 四库数据（`2026.12.7`）
本仓库**不包含**声纹与字幕数据库文件。请前往上游项目官方发布页获取 `localizationplus-db-2026.12.7` 四库资源（电台、歌曲、NPC、警频）：
- 官方发行页：https://github.com/liusihang/Veyra-LocalizationPlus/releases/tag/localizationplus-db-2026.12.7
- 准备与校验说明见 [docs/UPSTREAM_ANALYSIS.md](docs/UPSTREAM_ANALYSIS.md) 与 [prototype/veyra/stage.py](prototype/veyra/stage.py)。

### 2. 安装显示器端 APK
- 从本仓库 [Releases](https://github.com/vyouweiyou/ViceHUD-TV/releases) 下载 `ViceHUD-0.8.0-Veyra.apk` 安装到显示器（或按下方说明从源码自行编译）。
- 在显示器上打开 **ViceHUD**，按需授予录音与悬浮窗权限，选择 **HDMI 2 · PS5 · 实时字幕** 即可开始。

### 3. 启动 PC 满血算力协同模式（可选，推荐）
1. 确保 PC 安装了 Python 3.10+（含 `numpy`、`scipy`）以及 MinGW `g++`（用于首次自动编译 `pc-server/native/gamesub_compat.dll`，或通过环境变量 `MINGW_GXX` 指定编译器路径）。
2. 如使用 Wi-Fi / 局域网连接，以管理员身份运行一次 [pc-server/allow_wifi_firewall.bat](pc-server/allow_wifi_firewall.bat) 放行 TCP `37890` / UDP `37891`。
3. 双击 [pc-server/start_server.bat](pc-server/start_server.bat) 启动服务（静默后台启动可用 [pc-server/start_silent.vbs](pc-server/start_silent.vbs)，停止用 [pc-server/stop_server.bat](pc-server/stop_server.bat)）；显示器端会自动发现并连接 PC。

---

## 从源码构建 APK

由于构建脚本会基于上游 `Veyra-LocalizationPlus` 的 Python 模块打运行时补丁并链接 `peak_loops.cpp`，从源码构建前请先检出上游仓库：

```powershell
# 1. 在项目根目录克隆上游 Veyra-LocalizationPlus 到 upstream/
mkdir upstream
git clone https://github.com/liusihang/Veyra-LocalizationPlus.git upstream/Veyra-LocalizationPlus

# 2. 生成适配后的上游 Python 与 arm64 原生库资源
python prototype/full/prepare.py

# 3. 使用 Gradle 编译 arm64-v8a APK（需配置 Android SDK 34、NDK 与 Python 3.10）
cd prototype/full
gradle assembleDebug -PgameSubBuildPython="path\to\python310\python.exe"
```

更多早期探针与架构细节请参考 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) 与 [docs/DEVICE_REPORT.md](docs/DEVICE_REPORT.md)。

---

## 致谢与开源许可

- 核心音频指纹识别引擎与四库字幕数据源自开源项目 [Veyra-LocalizationPlus](https://github.com/liusihang/Veyra-LocalizationPlus)（GPL-3.0）。
- 小米/红米显示器系统特性调研与工具参考了 [MiTV-Beekeeper-Tools](https://github.com/MiTV-Beekeeper/MiTV-Beekeeper-Tools)（GPL-3.0）、OBS-RadioSub（GPL-3.0）及社区开源工具。
- 本项目遵循 [**GNU General Public License v3.0**](LICENSE) 开源，仅供学习与技术交流使用。
