# Aurallis Core for Android

**日本語** | **[English](README.en.md)**

[![Version](https://img.shields.io/badge/release-v1.0.1-d4b06c?style=flat-square)](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/tag/v1.0.1)
[![Platform](https://img.shields.io/badge/platform-Android%209.0%2B%20arm64--v8a-1b2434?style=flat-square)](#動作要件)
[![License](https://img.shields.io/badge/license-GPLv3-34d399?style=flat-square)](LICENSE)
[![Precision](https://img.shields.io/badge/DSP-64--bit%20FP64-7ab2f5?style=flat-square)](#主な機能)
[![BOOTHで支援](https://img.shields.io/badge/support-BOOTH-fc4d50?style=flat-square)](https://hamu-aurallis.booth.pm/)

**64-Bit FP64 ARM64 NEON オーディオ DSP エンジン ＆ 独自 UAC2 USB オーディオドライバ内蔵音楽プレーヤー（GNU GPLv3）**

Windows 版 [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) の 64-bit 浮動小数点（FP64）アップサンプリング・モジュレーション・出力段アナログモデリング **Aurallis Organic Engine**・高機能パラメトリック EQ を Android（`arm64-v8a` / Android 9.0+）へ移植し、Android OS ミキサーを完全バイパスする独自 UAC2 USB オーディオドライバと本格的な音楽プレーヤー（ローカル＋SMB2/SMB3 NAS 対応）を統合したアプリです。

> **最新正式リリース**：**`v1.0.1`**（[Releases から APK をダウンロード](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest)）

---

## スクリーンショット

| ライブラリ（2〜6列可変グリッド） | Now Playing | Aurallis Organic Engine | 12バンド FP64 PEQ ＆ かんたんEQ |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/player_library.png" width="210" alt="Aurallis Core Player Library" /> | <img src="docs/screenshots/now_playing.png" width="210" alt="Now Playing" /> | <img src="docs/screenshots/home_organic.png" width="210" alt="Aurallis Organic Engine" /> | <img src="docs/screenshots/peq_dsp.png" width="210" alt="12-Band FP64 PEQ" /> |

---

## 主な機能

### 1. 64-Bit FP64 ARM64 NEON DSP エンジン（`-O3 -fno-fast-math`）
- **Aurallis Organic Engine（PC 版同等 OLED デッキ ＆ 視覚表示）**：
  - `aura-tube-warm`（**ST-300B SET 真空管**）／`aura-tube-rich`（**KT88 パワー真空管**）／`aura-classa-pure`（**純 A 級半導体アンプ**）の 3 トポロジーを 64-bit FP64 で精密エミュレーション。
  - 各トポロジー専用の発光ベクター視覚表示（ドライブ量連動グロー・タップで ON/OFF）、推奨スイートスポット帯＆最適値ディテント付き精密スライダー（`TUBE/BIAS`, `IRON/BODY`, `H2↔H3`）、アナログ質感 ON / フラット切替を搭載。
- **12 バンド FP64 パラメトリック EQ ＆ Pre-DSP**：
  - 常時表示の **OLED リアルタイム周波数特性カーブ**（20 Hz〜20 kHz 対数軸・±12 dB・合成曲線＆選択バンド強調＆タップ選択ノード）。
  - **かんたんEQ（12 種・単一ボタン統合）**：`Harman ライク` / `POPS` / `ロック` / `ボーカル` / `ジャズ` / `クラシック` / `アコースティック` / `EDM / エレクトロ` / `ディープベース` / `ハイレゾ・エアリー` / `リラックス` / `小音量リスニング` をミニ波形プレビュー付きで即座に適用（自動プリアンプ保護付き）。
  - **マイプリセット（10 枠保存）**、自動プリアンプ補正、バンド別の詳細設定（`LS / PK / HS`・周波数・Q 値）、BS2B / ITD 高度クロスフィード、ISO 226 ダイナミック・ラウドネス、NOS DAC 逆 Sinc 高域補償、L/R バランス、極性反転（180°）。
- **アップサンプリング ＆ モジュレーション**：
  - フィルター：`aura-dpss-gauss-*` / `aura-apod-minimax-*` / `aura-hires-clean-Inter` / `aura-analog-*`（直線・中間・最小位相／非 LTI 適応過渡フィルター）
  - リアルタイム DSD 変調：軽量 `SDM7` / `SDM5`（DSD128 / DSD256 は 2 コア並列変調対応）
  - PCM ノイズシェーパー：`shaper-15 / 9 / 5`、`shaped-tpdf`、`tpdf`、`none`
- **FP64 高精度デジタルボリューム ＆ 保護機能**：
  - `−0.5 / +0.5 dB` 微調整＋ハード上限クランプ、`SafeHeadroom` クリップ保護、32 バンド OLED スペクトラムアナライザ（L/R 2 秒ピークホールド）。

### 2. ハイブリッド高音質出力
- **独自 C++20 UAC2 / UAC1 USB オーディオドライバ（`usbfs` 直接駆動）**：
  - Android OS ミキサーを完全バイパスし、USB-C 外部 DAC へ非同期アイソクロナス直接転送（最大 `PCM 768 kHz` / `DoP DSD256` / `Native DSD256`）。
  - 同レート曲切替時のシームレス USB ストリーム引き継ぎ、100% ロックフリー SPSC リングバッファ（フォアグラウンド 300 ms / バックグラウンド 800 ms 自動拡張）、80 ms xHCI ハードウェアキュー、Android ADPF（API 31+）保護を搭載。
- **Android DAP 内蔵 DAC 対応（Cayin N7 等）**：
  - OS 側 DTA（SRC バイパス）を通過する標準 `AudioTrack`（最大 176.4 / 192 kHz）出力に対応。

### 3. ローカル ＆ NAS（SMB2 / SMB3）統合音楽プレーヤー（Aurallis Core Player）
- **ビット厳密ネイティブ C++ デコーダ**：**FLAC**（16/24/32-bit）・**WAV**（PCM / Float）・**AIFF / AIFC**・**DSF（DSD64〜256）**
- **標準メディアデコーダ**：**MP3 / M4A (AAC / ALAC) / OGG / OPUS**
- **複数ローカルフォルダ ＆ 複数 NAS（SMB2 / SMB3）統合管理**：
  - LAN 自動検出（mDNS＋ポートスキャン）・共有フォルダ参照・任意 IP / ホスト名接続に対応。保存パスワードは Android Keystore（AES-256-GCM）で暗号化。
  - 8 MB RAM 先読みページキャッシュによるゼロ ROM 消費ストリーミングと、数万曲規模に対応する NDJSON インデックスキャッシュを搭載。
- **5 ビュー構成**：`アルバム`（ピンチ操作＆設定で **2〜6 列可変グリッド**）／`アーティスト`／`曲`／`フォルダ`（ルート起点の階層ツリー）／`プレイリスト`（常駐「お気に入り」＋カスタムプレイリスト作成・並び替え・元に戻す機能・**M3U8 / M3U 読込／出力／上書き保存**）。
- **Now Playing ＆ バックグラウンド再生**：
  - 縦長・折りたたみ（1:1）・横画面 2 ペインへ自動適応するフルスクリーン再生画面。ジャケットタップで DSP / 信号経路の詳細表示、下スワイプで戻る、上スワイプまたは `⌃` でボリューム／Organic／PEQ クイック設定シートを展開。
  - `MediaSessionCompat`＋通知シェード／ロック画面ジャケット＆再生操作、アプリ内 GitHub 単体アップデートに対応。

---

## 動作要件

- **OS**：Android 9.0（API 28）以降
- **アーキテクチャ**：64-bit ARM（`arm64-v8a`）
- **出力機器**：USB-C 外部 DAC（UAC2 / UAC1）、Android DAP 内蔵 DAC（DTA 対応機）、Bluetooth / 本体出力

---

## インストール ＆ アップデート方法

1. [Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest) から最新の `AurallisCore-Android-v1.0.1.apk` を Android 端末へダウンロードしてインストールしてください。
2. 既に旧バージョン（`v0.9.x-β` 等）をお使いの場合は、アプリ内 **左上 `≡` → `ABOUT ＆ アップデート` → `GitHub からアップデートを確認`** から直接ダウンロード・上書き更新できます（フォルダ・NAS 登録・お気に入り・プレイリスト・PEQ プリセット・各種 DSP 設定はそのまま引き継がれます）。

> **ご注意（聴覚保護・固定出力 DAC について）**
> - ハードウェアボリューム非搭載のドングル DAC（Questyle M15 等）をお使いの際は、必ず最初に音量上限設定を確認し、小さい音量から再生を開始してください。
> - DSD リアルタイム変換再生中は、他アプリの新規起動等による OS の省電力制御で音切れやノイズが発生する場合があります。他アプリを頻繁に併用される場合は **PCM モード** のご利用を推奨します。

---

## 開発者支援（BOOTH）

**Aurallis Core for Android** は GNU GPLv3 の下で全フィルター・全モジュレーター・Aurallis Organic Engine・独自 UAC2 ドライバ・SMB NAS 機能を完全無料・オープンソースとして公開しています。

もし日々のリスニングで気に入っていただけた場合、**BOOTH** からの任意のご支援は今後の新機能開発・実機 DAC 互換性検証・品質向上の大きな励みになります。

- **BOOTH（開発者支援ページ）**：https://hamu-aurallis.booth.pm/

アプリ内の **左上 `≡` → `ABOUT ＆ アップデート`** からもいつでも開くことができます。

---

## 関連リンク ＆ ライセンス

- **Windows 版 Aurallis Core**：https://github.com/hamu-Aurallis/AurallisCore
- **ライセンス**：GNU General Public License v3.0（[LICENSE](LICENSE)）
- **DSD** is a registered trademark of Sony Group Corporation.
