# Aurallis Core for Android

**[日本語 (Japanese)](README.md)** | **English**

[![Version](https://img.shields.io/badge/release-v1.1.0-d4b06c?style=flat-square)](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/tag/v1.1.0)
[![Platform](https://img.shields.io/badge/platform-Android%209.0%2B%20arm64--v8a-1b2434?style=flat-square)](#system-requirements)
[![License](https://img.shields.io/badge/license-GPLv3-34d399?style=flat-square)](LICENSE)
[![Precision](https://img.shields.io/badge/DSP-64--bit%20FP64-7ab2f5?style=flat-square)](#key-features)
[![Support on BOOTH](https://img.shields.io/badge/support-BOOTH-fc4d50?style=flat-square)](https://hamu-aurallis.booth.pm/)

**64-Bit FP64 ARM64 NEON Audio DSP Engine, Direct UAC2 USB Audio Driver, UPnP AV Renderer, and Local / SMB NAS Music Player for Android (GNU GPLv3).**

**Aurallis Core for Android** brings the end-to-end 64-bit floating-point (`FP64`) upsampling, real-time DSD modulation, **Aurallis Organic Engine** analog output-stage modeling, and 12-band parametric EQ of the Windows [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) engine to Android (`arm64-v8a` / Android 9.0+ / 16 KB page-size ready), paired with a custom C++20 UAC2 USB audio driver that completely bypasses the Android OS mixer, a lightweight UPnP AV Renderer, and a full-featured local + SMB2/SMB3 NAS music player.

> **Latest Stable Release**: **`v1.1.0`** ([Download APK from Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest))

---

## Screenshots

| Library (2–6 Column Pinch Grid) | Now Playing | Now Playing (RTA + EQ Curve) |
| :---: | :---: | :---: |
| <img src="docs/screenshots/player_library.png" width="230" alt="Aurallis Core Player Library" /> | <img src="docs/screenshots/now_playing.png" width="230" alt="Now Playing" /> | <img src="docs/screenshots/now_playing_rta.png" width="230" alt="Now Playing RTA and EQ Curve" /> |

| Home Console (Output / Volume / DSP) | Aurallis Organic Engine | 12-Band FP64 PEQ (Compact View) |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_console.png" width="230" alt="Home Console" /> | <img src="docs/screenshots/home_organic.png" width="230" alt="Aurallis Organic Engine" /> | <img src="docs/screenshots/peq_dsp.png" width="230" alt="12-Band FP64 PEQ" /> |

---

## Key Features

### 1. 64-Bit FP64 ARM64 NEON DSP Engine (`-O3 -fno-fast-math`)
- **Aurallis Organic Engine (Desktop-Grade OLED Deck & Live Visuals)**:
  - Models three analog output-stage topologies in full FP64: `aura-tube-warm` (**ST-300B SET Triode**), `aura-tube-rich` (**KT88 Power Tube**), and `aura-classa-pure` (**Discrete Pure Class-A Solid-State**).
  - Displays a live glowing miniature icon of the active topology on the non-scrolling Home console; tap to expand the full precision slider deck (`TUBE/BIAS`, `IRON/BODY`, `H2↔H3`, sweet-spot guides, and Voicing ON / Flat toggle) right in place.
- **12-Band FP64 Parametric EQ & Pre-DSP**:
  - Always-visible **OLED Real-Time Frequency Response Graph** (20 Hz–20 kHz log axis, ±12 dB, combined gold curve + selected-band overlay + tappable band nodes).
  - **Compact View Mode** (default, persisted across launches) showing Preamp + selected band with a quick 1–12 band selector strip, or toggle to full 12-band view anytime.
  - **12 Audiophile Quick EQ Presets + Flat (OFF)** with live mini frequency-response previews and automatic headroom preamp protection, **10 persistent My Preset slots**, separate **Flat (0 dB gain only)** vs **Reset Values (full Hz/Q/Type reset)**, plus **BS2B / ITD Crossfeed**, **ISO 226 Dynamic Loudness**, **NOS DAC Inverse-Sinc Compensation**, L/R Balance, and 180° Polarity Invert.
- **Upsampling & Modulation**:
  - Custom `aura-*` FIR filters (`aura-dpss-gauss-*`, `aura-apod-minimax-*`, `aura-hires-clean-Inter`, `aura-analog-*` including non-LTI adaptive transient).
  - Real-time `SDM7` / `SDM5` DSD modulators (2-core parallel modulation for DSD128/256) with **DSD Base Rate Family selection (Auto / 44.1 kHz Fixed / 48 kHz Fixed)**, plus PCM noise shapers (`shaper-15 / 9 / 5`, `shaped-tpdf`, `tpdf`, `none`).
- **FP64 Precision Digital Volume & Hearing Safety**:
  - `±0.5 dB` fine step buttons, hardware-safe volume ceiling clamp, `SafeHeadroom` peak protection, and compact **2-second peak-hold L/R dB meters**.
  - **First-Time USB DAC Safety Volume (−40 dB default)** & **Per-DAC (VID:PID) Profile Persistence** (volume, output mode, target rate, DSD family, and USB overrides).

### 2. Hybrid High-Resolution Output & Built-In UPnP AV Renderer
- **Custom C++20 UAC2 / UAC1 USB Audio Driver (Direct Linux `usbfs`)**:
  - Bypasses Android AudioFlinger completely for bit-exact asynchronous isochronous streaming to USB-C DACs up to **`PCM 768 kHz`**, **`DoP DSD256`**, and **`Native DSD256`**.
  - **ALSA Quirks Compatibility Table + Manual USB Overrides** (AltSetting, DSD packing, DoP alignment, max rate) with strict no-fallback DSD/DoP safety guards.
  - Dedicated decode producer thread (`DecodeRingBuffer`), lock-free SPSC ring buffer (300 ms FG / 800 ms BG), PCM shallow-underrun recovery, xHCI stall watchdog, kernel driver re-attach on stop (`USBDEVFS_CONNECT`), Android ADPF (API 31+), 60-second live 1 Hz telemetry history, and `.txt` diagnostic log export/share.
- **Android DAP Internal DAC Support (Cayin N7, Sony NW-WM1AM2, etc.)**:
  - Direct `AudioTrack` output up to `176.4 / 192 kHz` passing cleanly through Android DAP DTA (with Android 9–11 `Float32` write support and automatic stall recovery).
- **Lightweight UPnP AV Renderer**:
  - Stream hi-res audio from BubbleUPnP / mconnect (Qobuz, TIDAL, local servers) through an 8 MB RAM read-ahead cache into the full 64-bit DSP & Direct UAC2 output (mutually exclusive with the built-in player while active).

### 3. Local & NAS (SMB2 / SMB3) Music Player (`Aurallis Core Player`)
- **Bit-Exact Native C++ Decoders**: **FLAC** (16/24/32-bit), **WAV** (PCM & Float), **AIFF / AIFC**, and **DSF (DSD64–256)**, plus standard **MP3 / M4A (AAC / ALAC) / OGG / OPUS**.
- **Multi-Folder Local & Multi-NAS (SMB2 / SMB3) Library**:
  - LAN auto-discovery (mDNS + port scan), share browsing, arbitrary IP/hostname support, Android Keystore AES-256-GCM encrypted credentials, **automatic folder cover-image detection (`cover.jpg` / `folder.jpg` / any image in folder)**, 8 MB RAM read-ahead cache, and NDJSON index caching for 10,000+ track libraries.
- **Streamlined Navigation & Adaptive Now Playing**:
  - Clean left `≡` drawer with direct access to `Albums` (pinch-to-zoom **2–6 column grid**), `Artists`, `Tracks`, hierarchical `Folders`, and `Playlists` (persistent Favorites, custom playlists & **M3U8 / M3U import, export & in-place save**), plus a dedicated searchable **Settings** hub.
  - **Now Playing**: Tap the top-right waveform icon to overlay a live **32-band RTA spectrum + 64-bit EQ curve** directly over dimmed artwork with subtle Quick EQ / My Presets selectors; one-tap **`+` Add-to-Playlist** button next to Favorites; automatic startup GitHub Releases update notification.

---

## System Requirements

- **OS**: Android 9.0 (API 28) or higher
- **Architecture**: 64-bit ARM (`arm64-v8a`, 16 KB page-size aligned)
- **Output**: USB-C DAC (UAC2 / UAC1), Android DAP internal DAC (DTA), or standard audio output

---

## Installation & Updates

1. Download the latest `AurallisCore-Android-v1.1.0.apk` from **[Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest)** and install it on your Android device.
2. Aurallis Core checks GitHub Releases automatically on launch and notifies you when a new version is available (you can also update anytime from **`≡` → `アプリ情報・アップデート`** while preserving all library sources, playlists, PEQ presets, and DSP settings).

> **Hearing Safety Notice (Fixed-Output USB Dongle DACs)**
> - When connecting a new USB dongle DAC without hardware volume buttons (such as Questyle M15), Aurallis Core automatically lowers volume to −40 dB for hearing safety (configurable in **Settings → Volume & Protection**). Always verify your Volume Ceiling before playback.
> - During real-time DSD conversion, aggressive OS power management when launching heavy third-party apps may cause brief dropouts; **PCM mode** is recommended when actively multitasking.

---

## Support Development

**Aurallis Core for Android** is 100% free and open-source software under the GNU GPLv3 license — every filter, modulator, Aurallis Organic Engine topology, direct UAC2 USB driver, UPnP Renderer, and SMB NAS feature is unlocked for everyone.

If Aurallis Core enhances your portable listening and you would like to support ongoing DSP research, DAC compatibility testing, and future updates, optional donations are gratefully accepted on **BOOTH**:

- **BOOTH (Optional Developer Support)**: https://hamu-aurallis.booth.pm/

You can also open the support page anytime from **`≡` → `アプリ情報・アップデート`** inside the app.

---

## Links & License

- **Windows Edition (Aurallis Core)**: https://github.com/hamu-Aurallis/AurallisCore
- **License**: GNU General Public License v3.0 ([LICENSE](LICENSE))
- **DSD** is a registered trademark of Sony Group Corporation.
