# Changelog

All notable changes to **ViceHUD-TV (GameSub-TV)** are documented in this file.

> **Database Compatibility**: Releases `v0.5.0` through `v0.8.0` target the external `Veyra-LocalizationPlus` **`localizationplus-db-2026.12.7`** 4-library audio fingerprint & subtitle dataset.

---

## [v0.8.0] - 2026-12-10 (Public GPL-3.0 Open-Source Release: 2026-12-26)

### Added
- **PC Offload Server & Auto-Discovery (`pc-server/`)**: Full-power desktop 4-library C++20 recognition over LAN TCP (`37890`) / UDP broadcast auto-discovery (`37891`) and USB `adb reverse`, with one-click batch/silent launcher scripts and firewall helper.
- **Dual Mode Switching**: Seamless switching between **PC Offload Mode** and **On-Monitor Standalone Mode** inside `TvViewActivity`.
- **C++20 Native Acceleration (`prototype/full/native/`)**: Custom `compat_fast.cpp`, `gs_dsp.cpp`, and `npc_votes_fast.cpp` native modules compiled for both Android `arm64-v8a` and Windows `x64`.

### Changed
- Sanitized local machine paths (`start_silent.vbs`, `gamesub_pc_server.py`) and prepared clean GPL-3.0 open-source repository structure.

---

## [v0.7.3] - 2026-12-09

### Added
- Rebranded monitor app to **ViceHUD** with custom launcher icon & Android TV banner.
- Enhanced scrolling bilingual lyrics, song header equalizer bars, and police event status cards.

---

## [v0.5.0] - 2026-12-08

### Added
- Embedded Veyra 4-library recognition backend via Chaquopy Python 3.10 on Android 14 (`arm64-v8a`).
- Live HDMI 48 kHz PCM capture pipeline, native story-subtitle safe zone (`76%–86%`), and custom `hud-layout.json` import support.

---

## [v0.1.0 – v0.4.0] - 2026-12-06

### Added
- Stage 1 `TYPE_APPLICATION_OVERLAY` HDMI probe, `TvView` passthrough verification, 4-channel Canvas HUD demo, and HDMI PCM audio diagnostic tool (`HdmiPcmCheck`).
