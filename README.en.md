# Aurallis Core for Android

**[日本語 (Japanese)](README.md)** | **English**

[![Version](https://img.shields.io/badge/release-v1.2.0-d4b06c?style=flat-square)](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/tag/v1.2.0)
[![Platform](https://img.shields.io/badge/platform-Android%209.0%2B%20arm64--v8a-1b2434?style=flat-square)](#system-requirements)
[![License](https://img.shields.io/badge/license-GPLv3-34d399?style=flat-square)](LICENSE)
[![Precision](https://img.shields.io/badge/DSP-64--bit%20FP64-7ab2f5?style=flat-square)](#key-features)
[![Support on BOOTH](https://img.shields.io/badge/support-BOOTH-fc4d50?style=flat-square)](https://hamu-aurallis.booth.pm/)

**64-Bit FP64 ARM64 NEON Audio DSP Engine, Direct UAC2 USB Audio Driver, UPnP AV Renderer, and Local / SMB NAS Music Player for Android (GNU GPLv3).**

**Aurallis Core for Android** brings the end-to-end 64-bit floating-point (`FP64`) upsampling, real-time DSD modulation, **Aurallis Organic Engine** analog output-stage modeling, 12-band parametric EQ, and ITU-R BS.1770-4 Loudness Normalization of the Windows [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) engine to Android (`arm64-v8a` / Android 9.0+ / 16 KB page-size ready), paired with a custom C++20 UAC2 USB audio driver that completely bypasses the Android OS mixer, a lightweight UPnP AV Renderer, and a full-featured local + SMB2/SMB3 NAS music player.

> **Latest Stable Release**: **`v1.2.0`** ([Download APK from Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest))
>
> `v1.2.0` introduces the airy sky-mist **Light Mode (new default)** inspired by Windows v1.4.0, 64-bit FP64 **Loudness Normalization (Per-Track & Dynamic modes)**, **cold app-launch / sleep dropout elimination**, refined PEQ visual hierarchy, 16:9 responsive layout support, and accurate album `Hi-Res` badge detection.

---

## Screenshots

| Library (2–6 Column Grid & Hi-Res) | Now Playing (Light Mode) | Now Playing (Dark Mode · RTA + EQ) |
| :---: | :---: | :---: |
| <img src="docs/screenshots/player_library.png" width="230" alt="Aurallis Core Player Library" /> | <img src="docs/screenshots/now_playing.png" width="230" alt="Now Playing Light Mode" /> | <img src="docs/screenshots/now_playing_rta.png" width="230" alt="Now Playing Dark Mode RTA and EQ Curve" /> |

| Home Console (Light Mode) | Aurallis Organic Engine | 12-Band FP64 PEQ (Compact View) |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_console.png" width="230" alt="Home Console Light Mode" /> | <img src="docs/screenshots/home_organic.png" width="230" alt="Aurallis Organic Engine" /> | <img src="docs/screenshots/peq_dsp.png" width="230" alt="12-Band FP64 PEQ" /> |

<details>
<summary>More Screenshots (Loudness Normalization / Dark Mode Home)</summary>
<br />

| Loudness Normalization (BS.1770-4) | Home Console (Dark Mode) |
| :---: | :---: |
| <img src="docs/screenshots/dsp_loudness.png" width="230" alt="Loudness Normalization DSP" /> | <img src="docs/screenshots/home_console_dark.png" width="230" alt="Home Console Dark Mode" /> |

</details>

---

## Key Features

### 1. 64-Bit FP64 ARM64 NEON DSP Engine (`-O3 -fno-fast-math`)
- **Aurallis Organic Engine (Desktop-Grade Deck & Live Visuals)**:
  - Models three analog output-stage topologies in full FP64: `aura-tube-warm` (**ST-300B SET Triode**), `aura-tube-rich` (**KT88 Power Tube**), and `aura-classa-pure` (**Discrete Pure Class-A Solid-State**).
  - Displays a live glowing miniature icon of the active topology on the Home console; tap to expand the full precision slider deck (`TUBE/BIAS`, `IRON/BODY`, `H2↔H3`, sweet-spot guides, and Voicing ON / Flat toggle) right in place, with theme-matched controls and the iconic dark vacuum-tube / Class-A visual window.
- **12-Band FP64 Parametric EQ & Pre-DSP**:
  - Always-visible **Real-Time Frequency Response Graph** (20 Hz–20 kHz log axis, ±12 dB, combined gold curve + selected-band overlay + tappable band nodes).
  - **Compact View Mode** (default, persisted across launches) with clean visual hierarchy — high-contrast primary controls, muted secondary utilities (`Flat`, `Reset Values`, `Preamp`), and active-gain indicator dots on the 1–12 band selector strip — plus one-tap full 12-band view.
  - **12 Audiophile Quick EQ Presets + Flat (OFF)** with live mini frequency-response previews and automatic headroom preamp protection, **10 persistent My Preset slots**, separate **Flat (0 dB gain only)** vs **Reset Values (full Hz/Q/Type reset)**, plus **BS2B / ITD Crossfeed**, **ISO 226 Dynamic Loudness**, **NOS DAC Inverse-Sinc Compensation**, L/R Balance, and 180° Polarity Invert.
- **64-Bit FP64 Loudness Normalization (ITU-R BS.1770-4 / EBU R128)**:
  - **Per-Track (Constant, default)**: Preserves intra-track musical dynamics with a fixed per-track gain resolved via persistent cache → ReplayGain / R128 metadata tags → fast native C++ multi-point BS.1770-4 measurement (automatically falls back to Dynamic mode for unseekable UPnP streams).
  - **Dynamic (Real-Time)**: Continuously tracks K-weighted loudness in real time for smooth, consistent listening levels across any source.
  - Includes quick targets (`-23 EBU` / `-16 Standard` / `-14 Streaming` / `-11 Loud`) and a continuous `-24` to `-6 LUFS` target slider.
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
  - **Cold App-Launch & Sleep Dropout Elimination**: Dedicated decode producer thread (`DecodeRingBuffer` 1000 ms), lock-free SPSC ring buffer (300 ms FG / 2500 ms BG), lightweight 48 kHz silent AudioFlinger keep-alive stream (prevents aggressive OEM background-freezer throttling such as ColorOS Hans), one-tap **Battery Optimization Exemption** in Settings, PCM shallow-underrun recovery, 4.5 s xHCI stall watchdog, kernel driver re-attach on stop (`USBDEVFS_CONNECT`), Android ADPF (API 31+), 60-second live 1 Hz telemetry history, and `.txt` diagnostic log export/share.
- **Android DAP Internal DAC Support (Cayin N7, Sony NW-WM1AM2, etc.)**:
  - Direct `AudioTrack` output up to `176.4 / 192 kHz` (250 ms resilient buffer) passing cleanly through Android DAP DTA (with Android 9–11 `Float32` write support and automatic stall recovery).
- **Lightweight UPnP AV Renderer**:
  - Stream hi-res audio from BubbleUPnP / mconnect (Qobuz, TIDAL, local servers) through an 8 MB RAM read-ahead cache into the full 64-bit DSP & Direct UAC2 output (mutually exclusive with the built-in player while active).

### 3. Local & NAS (SMB2 / SMB3) Music Player & Adaptive Theme UI
- **Airy Sky-Mist Light Mode (Default) & Studio Dark Mode**:
  - Translucent frosted-white glass cards layered over a soft pastel sky-mist bokeh backdrop (ported from Windows Aurallis Core v1.4.0), switchable anytime with Dark Mode in **Settings → Display & Theme**.
  - Automatic responsive vertical scrolling on 16:9 and compact-height displays so Home controls never clip.
- **Bit-Exact Native C++ Decoders & Accurate `Hi-Res` Detection**:
  - **FLAC** (16/24/32-bit, including ID3v2-prefixed files), **WAV** (PCM & Float, including `JUNK`/`bext`/`LIST` chunks), **AIFF / AIFC**, and **DSF / DFF (DSD64–256)**, plus standard **MP3 / M4A (AAC / ALAC) / OGG / OPUS**.
  - Fast native header probing + automatic background library backfill for accurate `Hi-Res` badges across album cards.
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

1. Download the latest `AurallisCore-Android-v1.2.0.apk` from **[Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest)** and install it on your Android device.
2. Aurallis Core checks GitHub Releases automatically on launch and notifies you when a new version is available (you can also update anytime from **`≡` → `アプリ情報・アップデート`** while preserving all library sources, playlists, PEQ presets, and DSP settings; `v1.2.0` starts in the new Light Mode on first launch after updating).

> **Hearing Safety & Power Management Notice**
> - When connecting a new USB dongle DAC without hardware volume buttons (such as Questyle M15), Aurallis Core automatically lowers volume to −40 dB for hearing safety (configurable in **Settings → Volume & Protection**). Always verify your Volume Ceiling before playback.
> - `v1.2.0` greatly improves resilience against cold app-launch and screen-off dropouts; on devices with aggressive OEM battery managers, enabling **Settings → Battery Optimization Exemption** ensures rock-solid Direct USB / DSD playback during multitasking.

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
