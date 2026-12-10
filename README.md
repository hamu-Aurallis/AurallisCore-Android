# Aurallis Core for Android

**64-Bit FP64 ARM64 NEON オーディオ DSP エンジン ＆ 独自 UAC2 USB オーディオドライバ内蔵音楽プレーヤー（GNU GPLv3）**

Windows 版 [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) の 64-bit 浮動小数点（FP64）アップサンプリング・モジュレーション・アナログ出力段モデリング技術を Android（`arm64-v8a` / Android 9.0+）へ移植し、OS ミキサーを完全バイパスする独自 UAC2 USB オーディオドライバと本格的な音楽プレーヤー UI を統合したアプリです。

> **現在のステータス**：先行公開ベータ版（**`v0.9.0-β`**）

---

## 主な機能

### 1. 64-Bit FP64 ARM64 NEON DSP エンジン（`-O3 -fno-fast-math`）
- **アップサンプリングフィルター**：`aura-dpss-gauss-*` / `aura-apod-minimax-*` / `aura-hires-clean-Inter` / `aura-analog-*`（直線・中間・最小位相／非LTI適応過渡フィルター）
- **リアルタイム DSD 変調**：軽量 `SDM7` / `SDM5` モジュレータ（DSD128 / DSD256 は 2 コア並列変調対応）
- **PCM ノイズシェーパー**：`shaper-15 / 9 / 5`、`shaped-tpdf`、`tpdf`、`none`
- **Aurallis Organic Engine**：`SET 真空管` / `POWER 真空管` / `純A級半導体` の 64-bit 出力段アナログモデリング（Drive / Iron / H2↔H3 / 質感 ON・OFF）
- **64-bit Pre-DSP**：12 バンド パラメトリック EQ、BS2B / ITD クロスフィード、ISO 226 ダイナミック・ラウドネス、NOS DAC 逆 Sinc 高域補償、L/R バランス、極性反転
- **FP64 高精度デジタルボリューム**（`−0.5 / +0.5 dB` 微調整＋ハード上限クランプ）＋ `SafeHeadroom` クリップ保護 ＋ 32 バンド OLED スペクトラムアナライザ（L/R 2 秒ピークホールド）

### 2. ハイブリッド高音質出力
- **独自 C++20 UAC2 / UAC1 USB オーディオドライバ（`usbfs` 直接駆動）**：
  - Android OS ミキサーを完全バイパスし、USB-C DAC へ直接非同期アイソクロナス転送（最大 `PCM 768 kHz` / `DoP DSD256` / `Native DSD256`）。
  - 同レート曲切替時のシームレス USB 引き継ぎ、ロックフリー SPSC リングバッファ（フォアグラウンド 300 ms / バックグラウンド 800 ms 自動拡張）、80 ms xHCI ハードウェアキュー、ADPF（API 31+）保護を搭載。
- **Android DAP 内蔵 DAC 対応（Cayin N7 等）**：
  - OS 側 DTA（SRC バイパス）を確実に通過する標準 `AudioTrack`（最大 176.4 / 192 kHz、32-bit / Float32）出力。

### 3. 内蔵音楽プレーヤー
- **ビット厳密ネイティブ C++ デコーダ**：**FLAC**（16/24/32-bit）・**WAV**（PCM / Float）・**AIFF/AIFC**・**DSF（DSD64〜256）**
- **標準メディアデコーダ**：**MP3 / M4A (AAC/ALAC) / OGG / OPUS**
- **5 ビュー構成**：`アルバム`（2 列グリッド）／`アーティスト`／`曲`／`フォルダ`（ルート起点の階層ツリー）／`プレイリスト`（削除不可の常駐「お気に入り」＋カスタムプレイリスト作成・並び替え・元に戻す機能）
- **Now Playing フルスクリーン**：ジャケットタップで DSP・信号経路の詳細表示、シャッフル・リピート（OFF/ALL/1）・お気に入り、下スワイプで戻る・上スワイプでボリューム／Organic／PEQ クイックシート。
- **バックグラウンド再生 ＆ アプリ単体アップデート**：`MediaSessionCompat`＋通知シェード／ロック画面ジャケット＆再生操作、左上 `≡` メニューから GitHub リリースの自動確認・APK ダウンロード更新に対応。

---

## インストール ＆ アップデート方法

1. [Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases) から最新の `AurallisCore-Android-v*.apk` を Android 端末へダウンロードしてインストールしてください。
2. 以降のバージョンアップは、アプリ内 **左上 `≡` → `ABOUT ＆ アップデート` → `GitHub からアップデートを確認`** から直接ダウンロード・上書き更新できます（フォルダ設定・お気に入り・プレイリスト・DSP 設定は引き継がれます）。

> **ご注意（聴覚保護・固定出力 DAC について）**
> - ハードウェアボリューム非搭載のドングル DAC（Questyle M15 等）をお使いの際は、必ず最初に音量上限設定を確認し、小さい音量から再生を開始してください。
> - DSD リアルタイム変換再生中は、他アプリの新規起動等による OS の省電力制御で音切れやノイズが発生する場合があります。他アプリを頻繁に併用される場合は **PCM モード** のご利用を推奨します。

---

## 開発者支援・関連リンク

- **BOOTH（開発者支援）**：https://hamu-aurallis.booth.pm/
- **Windows 版 Aurallis Core**：https://github.com/hamu-Aurallis/AurallisCore
- **ライセンス**：GNU General Public License v3.0（[LICENSE](LICENSE)）
