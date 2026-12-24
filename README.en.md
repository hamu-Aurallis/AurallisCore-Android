# Aurallis Core for Android

**[日本語 (Japanese)](README.md)** | **English**

[![Version](https://img.shields.io/badge/release-v1.3.1-d4b06c?style=flat-square)](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/tag/v1.3.1)
[![Platform](https://img.shields.io/badge/platform-Android%209.0%2B%20arm64--v8a-1b2434?style=flat-square)](#system-requirements)
[![License](https://img.shields.io/badge/license-GPLv3-34d399?style=flat-square)](LICENSE)
[![Precision](https://img.shields.io/badge/DSP-64--bit%20FP64-7ab2f5?style=flat-square)](#key-features)
[![Support on BOOTH](https://img.shields.io/badge/support-BOOTH-fc4d50?style=flat-square)](https://hamu-aurallis.booth.pm/)

**64-Bit FP64 ARM64 NEON Audio DSP Engine, Direct UAC2 USB Audio Driver, UPnP AV Renderer, and Local / SMB NAS Music Player for Android (GNU GPLv3).**

**Aurallis Core for Android** brings the end-to-end 64-bit floating-point (`FP64`) upsampling, real-time DSD modulation, **Aurallis Organic Engine** analog output-stage modeling, 12-band parametric EQ, and ITU-R BS.1770-4 Loudness Normalization of the Windows [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) engine to Android (`arm64-v8a` / Android 9.0+ / 16 KB page-size ready), paired with a custom C++20 UAC2 USB audio driver that completely bypasses the Android OS mixer, a lightweight UPnP AV Renderer, and a full-featured local + SMB2/SMB3 NAS music player.

> **Latest Stable Release**: **`v1.3.1`** ([Download APK from Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest))
>
> `v1.3.1` adds official **FiiO HiFi Player Third-Party Native DSD Protocol** support — automatically detecting FiiO DAPs to stream **Native DSD64 / DSD128 / DSD256** (88.2 / 176.4 / 352.8 kHz; `AudioTrack` format `254` on Android 12+ and `21` on Android <12) and high-rate internal PCM up to **384 / 768 kHz** directly through FiiO's internal DAC, alongside all `v1.3.0` features including the **`HOME` hub**, **Synced Lyrics**, **Swipe-to-Queue**, **`.dff` (DSDIFF) & CUE sheets**, **metadata editing**, **folder filter bar**, and **`ⓘ` info popups**.

---

## Screenshots

| HOME (Quick Resume & Picks) | Now Playing (Blurred Backdrop) | Synced Lyrics (Tap-to-Seek) |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_hub.png" width="230" alt="Aurallis Core Home Hub" /> | <img src="docs/screenshots/now_playing.png" width="230" alt="Now Playing Light Mode" /> | <img src="docs/screenshots/now_playing_lyrics.png" width="230" alt="Synced Lyrics Overlay" /> |

| Playback Queue (Swipe Right) | CORE (Output, Volume & Sound) | Aurallis Organic Engine |
| :---: | :---: | :---: |
| <img src="docs/screenshots/now_playing_queue.png" width="230" alt="Now Playing Queue" /> | <img src="docs/screenshots/home_console.png" width="230" alt="Core Console Light Mode" /> | <img src="docs/screenshots/home_organic.png" width="230" alt="Aurallis Organic Engine" /> |

<details>
<summary>More Screenshots (Library / PEQ / DSP / Dark Mode RTA + EQ)</summary>
<br />

| Library (Folder Filter & 2–6 Col Grid) | 12-Band FP64 PEQ (Full-Screen) | DSP (Crossfeed, Loudness & Info) |
| :---: | :---: | :---: |
| <img src="docs/screenshots/player_library.png" width="230" alt="Aurallis Core Player Library" /> | <img src="docs/screenshots/peq_dsp.png" width="230" alt="12-Band FP64 PEQ" /> | <img src="docs/screenshots/dsp_loudness.png" width="230" alt="DSP and Loudness Normalization" /> |

| Now Playing (Dark Mode · RTA + EQ) | CORE Console (Dark Mode) |
| :---: | :---: |
| <img src="docs/screenshots/now_playing_rta.png" width="230" alt="Now Playing Dark Mode RTA and EQ Curve" /> | <img src="docs/screenshots/home_console_dark.png" width="230" alt="Core Console Dark Mode" /> |

</details>

---

## Key Features

### 1. 64-Bit FP64 ARM64 NEON DSP Engine (`-O3 -fno-fast-math`)
- **Aurallis Organic Engine (Desktop-Grade Deck & Live Visuals)**:
  - Models three analog output-stage topologies in full FP64 — including time-domain sag and hysteresis characteristics: `aura-tube-warm` (**ST-300B SET Triode**), `aura-tube-rich` (**KT88 Power Tube**), and `aura-classa-pure` (**Discrete Pure Class-A Solid-State**).
  - Features a live glowing miniature icon on the `CORE` tab, expandable precision sliders (`TUBE/BIAS`, `IRON/BODY`, `H2↔H3` with recommended sweet-spot guides), a **Voicing ON / Flat** toggle, and built-in **`ⓘ` info popups** explaining each audiophile setting.
- **12-Band FP64 Parametric EQ & DSP (Full-Screen from `CORE`)**:
  - Always-visible **Real-Time Frequency Response Graph** (20 Hz–20 kHz log axis, ±12 dB, combined gold curve + selected-band overlay + tappable band nodes) and persisted **Compact View Mode** with one-tap expansion to all 12 bands.
  - **12 Audiophile Quick EQ Presets + Flat (OFF)** with mini frequency previews and automatic headroom preamp protection, **10 persistent My Preset slots**, separate **Flat (0 dB gain only)** vs **Reset Values (full Hz/Q/Type reset)**, plus **BS2B / ITD Crossfeed**, **ISO 226 Dynamic Loudness**, **NOS DAC Inverse-Sinc Compensation**, L/R Balance, and 180° Polarity Invert.
- **64-Bit FP64 Loudness Normalization (ITU-R BS.1770-4 / EBU R128)**:
  - **Per-Track (Constant, default)**: Preserves intra-track dynamics with fixed per-track gain resolved via persistent cache → ReplayGain / R128 tags → fast native C++ multi-point BS.1770-4 measurement (automatically falls back to Dynamic mode for UPnP streams).
  - **Dynamic (Real-Time)**: Continuously tracks K-weighted loudness in real time, controlled by a desktop-style **horizontal LUFS seek bar (`-23` to `-10 LUFS`, default `-16 LUFS`, double-tap to reset)**.
- **Upsampling & Modulation**:
  - Custom `aura-*` FIR filters (`aura-dpss-gauss-*`, `aura-apod-minimax-*`, `aura-hires-clean-Inter`, `aura-analog-*` including non-LTI adaptive transient).
  - Real-time `SDM7` / `SDM5` DSD modulators (2-core parallel modulation for DSD128/256) with **DSD Base Rate Family selection (Auto / 44.1 kHz Fixed / 48 kHz Fixed)**, plus PCM noise shapers (`shaper-15 / 9 / 5`, `shaped-tpdf`, `tpdf`, `none`).
- **FP64 Precision Digital Volume & Hearing Safety**:
  - `±0.5 dB` fine step buttons, hardware-safe volume ceiling clamp, `SafeHeadroom` peak protection, and compact **2-second peak-hold L/R dB meters**.
  - **First-Time USB DAC Safety Volume (−40 dB default)** & **Per-DAC (VID:PID) Profile Persistence** (volume, output mode, target rate, DSD family, assigned PEQ, and USB overrides).

### 2. Hybrid High-Resolution Output & Built-In UPnP AV Renderer
- **Custom C++20 UAC2 / UAC1 USB Audio Driver (Direct Linux `usbfs`)**:
  - Bypasses Android AudioFlinger completely for bit-exact asynchronous isochronous streaming to USB-C DACs up to **`PCM 768 kHz`**, **`DoP DSD256`**, and **`Native DSD256`**.
  - **ALSA Quirks Compatibility Table + Manual USB Overrides** (AltSetting, DSD packing, DoP alignment, max rate) with strict no-fallback DSD/DoP safety guards.
  - **Cold App-Launch & Sleep Dropout Elimination**: Dedicated decode producer thread (`DecodeRingBuffer` 1000 ms), lock-free SPSC ring buffer (300 ms FG / 2500 ms BG), lightweight 48 kHz silent AudioFlinger keep-alive stream, one-tap **Battery Optimization Exemption** in Settings, PCM shallow-underrun recovery, 4.5 s xHCI stall watchdog, kernel driver re-attach on stop (`USBDEVFS_CONNECT`), Android ADPF (API 31+), 60-second live 1 Hz telemetry history, and `.txt` diagnostic log export/share.
- **Android DAP Internal DAC Support (FiiO DAPs, Cayin N7, Sony NW-WM1AM2, etc.)**:
  - **FiiO HiFi Player Native DSD Protocol**: Automatically detects FiiO DAP capabilities via system properties to output **Native DSD64 / DSD128 / DSD256** (fixed 44.1 kHz clock family, `0x69` DSD silence pre-roll, clickless cosine fade-out & silence tail, seamless track handover) and high-rate internal PCM up to **384 / 768 kHz**.
  - Standard Android DAPs use direct `AudioTrack` output up to `176.4 / 192 kHz` (250 ms resilient buffer) passing cleanly through DTA (with Android 9–11 `Float32` write support and automatic stall recovery).
- **Lightweight UPnP AV Renderer**:
  - Stream hi-res audio from BubbleUPnP / mconnect (Qobuz, TIDAL, local servers) through an 8 MB RAM read-ahead cache into the full 64-bit DSP & Direct UAC2 output (mutually exclusive with the built-in player while active).

### 3. Local & NAS (SMB2 / SMB3) Music Player & 3-Tab UI
- **3-Tab `HOME` / `CORE` / `PLAYER` Navigation & Adaptive Theme**:
  - **New `HOME` Tab**: On-device local listening history powers **Quick Resume**, **Frequently Played**, **Recommended for You**, **Playlists**, **Recently Added Albums**, and **Hi-Res / DSD Selections**, with `⋮` menus to jump to albums or append tracks to the playback queue.
  - **`CORE` Tab**: Clean 3-panel audio console for Output, Volume, and Sound Quality (`Organic Engine`, `Conversion`, full-screen `PEQ`, and full-screen `DSP`).
  - **`PLAYER` Tab**: `Albums` (pinch-to-zoom **2–6 column grid**), `Artists`, `Tracks`, `Folders`, and `Playlists` (Favorites, custom playlists & **M3U8 / M3U import, export & in-place save**), featuring a slim **top folder hierarchy filter bar** across Albums, Artists, and Tracks.
  - Airy sky-mist **Light Mode (default)** and Studio **Dark Mode**, switchable anytime.
- **Bit-Exact Native C++ Decoders, `.dff` DSDIFF, CUE Sheets & Metadata Editing**:
  - **FLAC** (16/24/32-bit, including ID3v2-prefixed files), **WAV** (PCM & Float, including `JUNK`/`bext`/`LIST` chunks), **AIFF / AIFC**, **DSF & DFF (native DSD64–256 playback with green `DSD` badges)**, plus **MP3 / M4A (AAC / ALAC) / OGG / OPUS**.
  - **Full CUE Sheet Support** (external `.cue` & embedded FLAC `CUESHEET` with auto UTF-8/Shift-JIS detection and sample-accurate track boundaries).
  - **Fast Embedded Tag Reader** over both SMB2/SMB3 and local SAF (including automatic healing of corrupted `????` ISO-8859-1 ripper tags) plus direct **Local Metadata Editing** for albums and tracks.
  - **Multi-Folder Local & Multi-NAS (SMB2 / SMB3)**: LAN auto-discovery, Android Keystore AES-256-GCM credential encryption, automatic folder cover-image detection, 8 MB RAM read-ahead cache, and NDJSON library index caching.
- **Redesigned Now Playing (Lyrics, Swipe Queue, RTA + EQ & Signal Path)**:
  - Softly blurred artwork backdrop with a smooth Gaussian-glow seek bar.
  - **Synced Lyrics**: Prioritizes sibling `.lrc` files (local SAF & SMB) and embedded audio lyrics (`LYRICS` / `USLT` / `©lyr`), seamlessly falling back to online LRCLIB lookup with short-version rejection, persistent caching, and **tap-to-seek**.
  - **Swipe Right to Playback Queue**: View, play, reorder (`↑`/`↓`), and remove (`✕`) queued tracks over the same blurred artwork backdrop (with a subtle `ー ・` / `・ ー` page indicator and "Add to Queue" across all `HOME` and `PLAYER` `⋮` menus).
  - Tap the waveform button for a live **32-band RTA + 64-bit EQ curve overlay**, or tap the artwork for full **Output / Bitrate / DSP Signal Path** telemetry. Optional full-screen **Lock Screen Artwork** display is available in **Settings → Display & Controls** (off by default).

---

## System Requirements

- **OS**: Android 9.0 (API 28) or higher
- **Architecture**: 64-bit ARM (`arm64-v8a`, 16 KB page-size aligned)
- **Output**: USB-C DAC (UAC2 / UAC1), Android DAP internal DAC (DTA), or standard audio output

---

## Installation & Updates

1. Download the latest `AurallisCore-Android-v1.3.1.apk` from **[Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest)** and install it on your Android device.
2. Aurallis Core checks GitHub Releases automatically on launch and notifies you when a new version is available (you can also update anytime from **`≡` → `アプリ情報・アップデート`** while preserving all library sources, playlists, PEQ presets, and DSP settings).

> **Hearing Safety & Power Management Notice**
> - When connecting a new USB dongle DAC without hardware volume buttons (such as Questyle M15), Aurallis Core automatically lowers volume to −40 dB for hearing safety (configurable in **Settings → Volume & Protection**). Always verify your Volume Ceiling before playback.
> - On devices with aggressive OEM battery managers, enabling **Settings → Battery Optimization Exemption** ensures rock-solid Direct USB / DSD playback during multitasking and screen-off listening.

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
