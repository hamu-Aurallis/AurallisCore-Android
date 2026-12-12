# Aurallis Core for Android

**[日本語 (Japanese)](README.md)** | **English**

[![Version](https://img.shields.io/badge/release-v1.0.1-d4b06c?style=flat-square)](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/tag/v1.0.1)
[![Platform](https://img.shields.io/badge/platform-Android%209.0%2B%20arm64--v8a-1b2434?style=flat-square)](#system-requirements)
[![License](https://img.shields.io/badge/license-GPLv3-34d399?style=flat-square)](LICENSE)
[![Precision](https://img.shields.io/badge/DSP-64--bit%20FP64-7ab2f5?style=flat-square)](#key-features)
[![Support on BOOTH](https://img.shields.io/badge/support-BOOTH-fc4d50?style=flat-square)](https://hamu-aurallis.booth.pm/)

**64-Bit FP64 ARM64 NEON Audio DSP Engine, Direct UAC2 USB Audio Driver, and Local / SMB NAS Music Player for Android (GNU GPLv3).**

**Aurallis Core for Android** brings the end-to-end 64-bit floating-point (`FP64`) upsampling, real-time DSD modulation, **Aurallis Organic Engine** analog output-stage modeling, and parametric EQ of the Windows [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) engine to Android (`arm64-v8a` / Android 9.0+), paired with a custom C++20 UAC2 USB audio driver that completely bypasses the Android OS mixer and a full-featured local + SMB2/SMB3 NAS music player.

> **Latest Stable Release**: **`v1.0.1`** ([Download APK from Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest))

---

## Screenshots

| Library (2–6 Column Pinch Grid) | Now Playing | Aurallis Organic Engine | 12-Band FP64 PEQ & Quick EQ |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/player_library.png" width="210" alt="Aurallis Core Player Library" /> | <img src="docs/screenshots/now_playing.png" width="210" alt="Now Playing" /> | <img src="docs/screenshots/home_organic.png" width="210" alt="Aurallis Organic Engine" /> | <img src="docs/screenshots/peq_dsp.png" width="210" alt="12-Band FP64 PEQ" /> |

---

## Key Features

### 1. 64-Bit FP64 ARM64 NEON DSP Engine (`-O3 -fno-fast-math`)
- **Aurallis Organic Engine (Desktop-Grade OLED Deck & Visuals)**:
  - Models three analog output-stage topologies in full FP64: `aura-tube-warm` (**ST-300B SET Triode**), `aura-tube-rich` (**KT88 Power Tube**), and `aura-classa-pure` (**Discrete Pure Class-A Solid-State**).
  - Features live glowing vector showcase art per topology (glow scales with drive/body; tap to toggle power), precision sliders with emerald sweet-spot bands & optimal detents (`TUBE/BIAS`, `IRON/BODY`, `H2↔H3`), and Voicing ON / Flat FR toggle.
- **12-Band FP64 Parametric EQ & Pre-DSP**:
  - Always-visible **OLED Real-Time Frequency Response Graph** (20 Hz–20 kHz log axis, ±12 dB, combined gold curve + selected-band overlay + tappable band nodes).
  - **12 Audiophile Quick EQ Presets** consolidated into one selector with live mini frequency-response previews and automatic headroom preamp protection, plus **10 persistent My Preset slots** and per-band filter controls (`LS / PK / HS`, Hz, Q).
  - Includes **BS2B / Advanced ITD Crossfeed**, **ISO 226 Dynamic Loudness**, **NOS DAC Inverse-Sinc Compensation**, L/R Balance, and 180° Polarity Invert.
- **Upsampling & Modulation**:
  - Custom `aura-*` FIR filters (`aura-dpss-gauss-*`, `aura-apod-minimax-*`, `aura-hires-clean-Inter`, `aura-analog-*` including non-LTI adaptive transient).
  - Real-time `SDM7` / `SDM5` DSD modulators (2-core parallel modulation for DSD128/256) and PCM noise shapers (`shaper-15 / 9 / 5`, `shaped-tpdf`, `tpdf`, `none`).
- **FP64 Precision Digital Volume & Safety**:
  - `±0.5 dB` fine step buttons, hardware-safe hard volume ceiling clamp, `SafeHeadroom` look-ahead peak protection, and 32-band OLED spectrum analyzer with 2-second L/R peak hold.

### 2. Hybrid High-Resolution Audio Output
- **Custom C++20 UAC2 / UAC1 USB Audio Driver (Direct Linux `usbfs`)**:
  - Bypasses Android AudioFlinger/mixer completely for bit-exact asynchronous isochronous streaming to USB-C DACs up to **`PCM 768 kHz`**, **`DoP DSD256`**, and **`Native DSD256`**.
  - Lock-free SPSC ring buffer (300 ms foreground / 800 ms background auto-expansion), 80 ms xHCI hardware queue, seamless same-rate track handover, and Android ADPF (API 31+) scheduling hints.
- **Android DAP Internal DAC Support (e.g. Cayin N7)**:
  - Direct `AudioTrack` output up to `176.4 / 192 kHz` passing cleanly through Android DAP DTA (SRC bypass).

### 3. Local & NAS (SMB2 / SMB3) Music Player (`Aurallis Core Player`)
- **Bit-Exact Native C++ Decoders**: **FLAC** (16/24/32-bit), **WAV** (PCM & Float), **AIFF / AIFC**, and **DSF (DSD64–256)**, plus standard **MP3 / M4A (AAC / ALAC) / OGG / OPUS**.
- **Multi-Folder Local & Multi-NAS (SMB2 / SMB3) Library**:
  - LAN auto-discovery (mDNS + port scan), share browsing, arbitrary IP/hostname support, Android Keystore AES-256-GCM encrypted credentials, 8 MB RAM read-ahead cache (zero ROM consumption streaming), and NDJSON index caching for 10,000+ track libraries.
- **5 Library Views & Adaptive Now Playing**:
  - `Albums` (pinch-to-zoom **2–6 column grid**), `Artists`, `Tracks`, hierarchical `Folders`, and `Playlists` (persistent Favorites, custom playlists & reordering, and **M3U8 / M3U import, export & in-place save**), plus responsive Now Playing (portrait, 1:1 foldables, and landscape 2-pane) and built-in GitHub Releases self-updater.

---

## System Requirements

- **OS**: Android 9.0 (API 28) or higher
- **Architecture**: 64-bit ARM (`arm64-v8a`)
- **Output**: USB-C DAC (UAC2 / UAC1), Android DAP internal DAC (DTA), or standard audio output

---

## Installation & Updates

1. Download the latest `AurallisCore-Android-v1.0.1.apk` from **[Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest)** and install it on your Android device.
2. Future updates can be downloaded and installed directly from inside the app via **`≡` → `ABOUT & アップデート` → `GitHub からアップデートを確認`** while preserving all library sources, playlists, PEQ presets, and DSP settings.

> **Hearing Safety Notice (Fixed-Output USB Dongle DACs)**
> - When using dongle DACs without hardware volume buttons (such as Questyle M15), always verify your Volume Ceiling setting first and start playback at a low digital volume.
> - During real-time DSD conversion, aggressive OS power management when launching heavy third-party apps may cause brief dropouts; **PCM mode** is recommended when actively multitasking.

---

## Support Development

**Aurallis Core for Android** is 100% free and open-source software under the GNU GPLv3 license — every filter, modulator, Aurallis Organic Engine topology, direct UAC2 USB driver, and SMB NAS feature is unlocked for everyone.

If Aurallis Core enhances your portable listening and you would like to support ongoing DSP research, DAC compatibility testing, and future updates, optional donations are gratefully accepted on **BOOTH**:

- **BOOTH (Optional Developer Support)**: https://hamu-aurallis.booth.pm/

You can also open the support page anytime from **`≡` → `ABOUT & アップデート`** inside the app.

---

## Links & License

- **Windows Edition (Aurallis Core)**: https://github.com/hamu-Aurallis/AurallisCore
- **License**: GNU General Public License v3.0 ([LICENSE](LICENSE))
- **DSD** is a registered trademark of Sony Group Corporation.
