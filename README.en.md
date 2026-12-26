# ViceHUD-TV (GameSub-TV)

<p align="center">
  <b>GTA VI Supplementary Chinese Subtitles &amp; 4-Channel HUD for Unmodified PS5 + Android Smart Monitors (On-Device &amp; PC Offload Dual Mode)</b>
</p>

<p align="center">
  <a href="README.md">简体中文</a> | <b>English</b> ·
  <a href="https://github.com/vyouweiyou/ViceHUD-TV/releases">Releases</a> ·
  <a href="CHANGELOG.md">Changelog</a> ·
  <a href="https://github.com/vyouweiyou/ViceHUD-Native">Jailbroken PS5 Native Edition (ViceHUD-Native)</a>
</p>

---

## Overview

**ViceHUD-TV** targets **unmodified (non-jailbroken) PS5** consoles connected directly over HDMI to Android 14 / Android TV smart monitors (verified on **Redmi G Pro 32U 2026**). The monitor captures 48 kHz HDMI PCM audio internally and renders a 4-channel Canvas HUD using Veyra audio fingerprinting — with no capture card required.

- **PC Offload Mode (Recommended)**: Streams HDMI PCM over LAN TCP (`37890`, with UDP `37891` auto-discovery) or USB `adb reverse` to a Windows PC running the full-power C++20-accelerated 4-library engine, pushing HUD snapshots back in real time.
- **Standalone On-Monitor Mode**: Runs embedded Chaquopy Python 3.10 + arm64 C++20 native DSP directly on the monitor when no PC is running.
- **4-Channel Native Canvas HUD**: Left tactical police panel, right scrolling bilingual lyrics + song banner, and bottom NPC / radio subtitles with automatic avoidance of the 76%–86% native story-subtitle safe zone.

> 💡 **Have a jailbroken PS5?** Use the sibling project [**ViceHUD-Native**](https://github.com/vyouweiyou/ViceHUD-Native) — a 100% offline on-device PS5 payload (~68 MB, zero fingerprint DB, native 4K Scaleform/GFx).

---

## Quick Start (Players)

1. Download **`ViceHUD-0.8.0-Veyra.apk`** from [Releases](https://github.com/vyouweiyou/ViceHUD-TV/releases) and install it on your Android monitor.
2. Download the external 4-library audio fingerprint & subtitle database (**`localizationplus-db-2026.12.7`**) from [Veyra-LocalizationPlus Releases](https://github.com/liusihang/Veyra-LocalizationPlus/releases/tag/localizationplus-db-2026.12.7) and stage it with `prototype/veyra/stage.py` (database versioning is independent from the APK).
3. Launch **ViceHUD** on the monitor, grant audio recording & overlay permissions, and select **HDMI 2 · PS5 · 实时字幕**.

---

## Compatibility Matrix

| Device / Host | OS | Status | Notes |
| :--- | :--- | :--- | :--- |
| **Redmi G Pro 32U 2026** | Android 14 (API 34, arm64-v8a) | ✅ Live-verified | `TvView` passthrough + internal 48 kHz HDMI PCM capture + 4-channel HUD |
| Other Xiaomi / Redmi Android TV Monitors | Android 11–14 (arm64-v8a) | 🧪 Experimental | Verify HDMI PCM routing using the built-in HDMI audio diagnostic tool |
| Third-Party Android TV / Smart Monitors | Android 8.0+ (API 26+) | ⚠️ Unverified | Depends on vendor HDMI In audio routing & overlay policy; see `docs/DEVICE_REPORT.md` |
| PC Offload Server (Windows 10/11 x64) | Python 3.10+ | ✅ Live-verified | LAN TCP `37890` / UDP `37891` auto-discovery & USB `adb reverse` |

---

## Building from Source & Running the PC Offload Server (Developers)

### 1. Clone Upstream Veyra & Stage Patched Modules (Required for both APK build and PC Server)

```powershell
mkdir upstream
git clone https://github.com/liusihang/Veyra-LocalizationPlus.git upstream/Veyra-LocalizationPlus

# --ndk is required to compile libgamesub_compat.so and stage patched upstream Python into
# prototype/full/build/generated/upstream/python
python prototype/full/prepare.py --ndk "C:\Path\To\Android\Sdk\ndk\27.2.12479018"
```

### 2. Start the PC Offload Server (`pc-server/`)

Prerequisites before running `pc-server/start_server.bat`:
1. Step 1 completed (`prototype/full/build/generated/upstream/python` exists).
2. Python 3.10+ with `numpy` and `scipy` installed (`pip install numpy scipy`).
3. Staged Veyra `2026.12.7` database placed at `../GameSub-TV-Data/veyra-db/staged-2026.12.7/GameSub` (or `%LOCALAPPDATA%\GameSub-TV\veyra-db\staged-2026.12.7\GameSub`).
4. MinGW-w64 `g++` on `PATH` (or `MINGW_GXX` env var) to auto-compile `pc-server/native/gamesub_compat.dll` on first launch.
5. For LAN Wi-Fi discovery, run `pc-server/allow_wifi_firewall.bat` once as Administrator.

### 3. Build the Android APK (Gradle + Chaquopy)

```powershell
cd prototype/full
gradle assembleDebug -PgameSubBuildPython="C:\Path\To\Python310\python.exe"
```

---

## Credits & License

- Built on audio fingerprinting & 4-library subtitle data from [Veyra-LocalizationPlus](https://github.com/liusihang/Veyra-LocalizationPlus) (GPL-3.0).
- Hardware research informed by [MiTV-Beekeeper-Tools](https://github.com/MiTV-Beekeeper/MiTV-Beekeeper-Tools) (GPL-3.0) and OBS-RadioSub (GPL-3.0).
- Licensed under the [**GNU General Public License v3.0**](LICENSE).
