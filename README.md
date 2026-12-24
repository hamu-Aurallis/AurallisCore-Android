# Aurallis Core for Android

**日本語** | **[English](README.en.md)**

[![Version](https://img.shields.io/badge/release-v1.3.1-d4b06c?style=flat-square)](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/tag/v1.3.1)
[![Platform](https://img.shields.io/badge/platform-Android%209.0%2B%20arm64--v8a-1b2434?style=flat-square)](#動作要件)
[![License](https://img.shields.io/badge/license-GPLv3-34d399?style=flat-square)](LICENSE)
[![Precision](https://img.shields.io/badge/DSP-64--bit%20FP64-7ab2f5?style=flat-square)](#主な機能)
[![BOOTHで支援](https://img.shields.io/badge/support-BOOTH-fc4d50?style=flat-square)](https://hamu-aurallis.booth.pm/)

**64-Bit FP64 ARM64 NEON オーディオ DSP エンジン ＆ 独自 UAC2 USB オーディオドライバ内蔵音楽プレーヤー（GNU GPLv3）**

Windows 版 [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) の 64-bit 浮動小数点（FP64）アップサンプリング・リアルタイム DSD 変調・出力段アナログモデリング **Aurallis Organic Engine**・12 バンド パラメトリック EQ・ITU-R BS.1770-4 ラウドネス・ノーマライゼーションを Android（`arm64-v8a` / Android 9.0+ / 16 KB ページ対応）へ移植し、OS ミキサーを完全バイパスする独自 UAC2 USB オーディオドライバ、ローカル＋NAS（SMB2/SMB3）音楽プレーヤー、軽量 UPnP AV レンダラーを統合したアプリです。

> **最新正式リリース**：**`v1.3.1`**（[Releases から APK をダウンロード](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest)）
>
> `v1.3.1` では、**FiiO HiFi プレーヤー公式サードパーティ向けネイティブ DSD 再生プロトコル**に完全対応し、FiiO DAP の内蔵 DAC から **Native DSD64 / DSD128 / DSD256**（88.2 / 176.4 / 352.8 kHz・Android 12+ format `254` / Android 12 未満 `21`）および端末上限までの高レート PCM（最大 384 / 768 kHz）を直接出力できるようになりました。さらに `v1.3.0` で刷新した新 **`HOME` ハブ**、**同期歌詞表示**、**右スワイプ再生リスト編集**、**`.dff`（DSDIFF）＆ CUE シート対応**、**メタ情報編集**、**フォルダ階層フィルターバー**、**`ⓘ` 解説ポップアップ**もすべて搭載しています。

---

## スクリーンショット

| HOME（クイック再開・おすすめハブ） | Now Playing（ブラー背景・発光シーク） | 同期歌詞表示（行タップシーク対応） |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_hub.png" width="230" alt="Aurallis Core Home Hub" /> | <img src="docs/screenshots/now_playing.png" width="230" alt="Now Playing Light Mode" /> | <img src="docs/screenshots/now_playing_lyrics.png" width="230" alt="Synced Lyrics Overlay" /> |

| 再生リスト（右スワイプ・並替／削除） | CORE（出力・音量・音質設定） | Aurallis Organic Engine |
| :---: | :---: | :---: |
| <img src="docs/screenshots/now_playing_queue.png" width="230" alt="Now Playing Queue" /> | <img src="docs/screenshots/home_console.png" width="230" alt="Core Console Light Mode" /> | <img src="docs/screenshots/home_organic.png" width="230" alt="Aurallis Organic Engine" /> |

<details>
<summary>その他のスクリーンショット（ライブラリ / PEQ / DSP / ダークモード RTA＋EQ）</summary>
<br />

| ライブラリ（フォルダ階層・2〜6列表示） | 12バンド FP64 PEQ（全画面・縮小表示） | DSP（クロスフィード・ラウドネス・ⓘ解説） |
| :---: | :---: | :---: |
| <img src="docs/screenshots/player_library.png" width="230" alt="Aurallis Core Player Library" /> | <img src="docs/screenshots/peq_dsp.png" width="230" alt="12-Band FP64 PEQ" /> | <img src="docs/screenshots/dsp_loudness.png" width="230" alt="DSP and Loudness Normalization" /> |

| Now Playing（ダークモード・RTA＋EQ） | CORE（ダークモード） |
| :---: | :---: |
| <img src="docs/screenshots/now_playing_rta.png" width="230" alt="Now Playing Dark Mode RTA and EQ Curve" /> | <img src="docs/screenshots/home_console_dark.png" width="230" alt="Core Console Dark Mode" /> |

</details>

---

## 主な機能

### 1. 64-Bit FP64 ARM64 NEON DSP エンジン（`-O3 -fno-fast-math`）
- **Aurallis Organic Engine（PC 版準拠デッキ ＆ 視覚表示）**：
  - `aura-tube-warm`（**ST-300B SET 真空管**）／`aura-tube-rich`（**KT88 パワー真空管**）／`aura-classa-pure`（**純 A 級半導体アンプ**）の 3 トポロジーを時間軸特性まで含め 64-bit FP64 で精密エミュレーション。
  - `CORE` の音質設定パネルにリアルタイム発光ミニロゴを表示し、タップで展開（`TUBE/BIAS`, `IRON/BODY`, `H2↔H3` 精密スライダー＋推奨スイートスポット帯＋`質感 ON / フラット` 切替）。各専門項目には **`ⓘ` 解説ポップアップ** を備えています。
- **12 バンド FP64 パラメトリック EQ ＆ DSP（`CORE` 音質設定から全画面展開）**：
  - 常時表示の **リアルタイム周波数特性カーブ**（20 Hz〜20 kHz 対数軸・±12 dB・合成曲線＆選択バンド強調＆タップ選択ノード）、デフォルト **縮小表示**（ワンタップで全 12 バンド表示切替・状態永続化）。
  - **かんたんEQ（12 種＋フラット(OFF)）**（ミニ波形プレビュー＆自動プリアンプ保護付き）、**マイプリセット（10 枠保存）**、`フラット` と `値をリセット` の分離。
  - **BS2B / ITD 高度クロスフィード**、**ISO 226 ダイナミック・ラウドネス**、**NOS DAC 逆 Sinc 高域補償**、L/R バランス、極性反転（180°）。
- **64-bit FP64 ラウドネス・ノーマライゼーション（ITU-R BS.1770-4 / EBU R128）**：
  - **曲ごと（一定）**（既定）：キャッシュ → ReplayGain / R128 タグ → ネイティブ C++ 高速多点 BS.1770-4 解析により、曲中のダイナミクスを損なわず曲間・アルバム間の音量差を自然に揃えます（UPnP ストリーム時は自動で動的モードへフォールバック）。
  - **動的（リアルタイム）**：リアルタイム K 重み付け測定で滑らかに音量均一化。Windows 版準拠の **横向き LUFS シークバー（`-23`〜`-10 LUFS`・既定 `-16 LUFS`・ダブルタップでリセット）** を搭載。
- **アップサンプリング ＆ モジュレーション**：
  - フィルター：`aura-dpss-gauss-*` / `aura-apod-minimax-*` / `aura-hires-clean-Inter` / `aura-analog-*`（直線・中間・最小位相／非 LTI 適応過渡フィルター）
  - リアルタイム DSD 変調：軽量 `SDM7` / `SDM5`（DSD128 / DSD256 は 2 コア並列変調対応）、**DSD ベースレート系統設定（自動 / 44.1 kHz 系固定 / 48 kHz 系固定）** 搭載
  - PCM ノイズシェーパー：`shaper-15 / 9 / 5`、`shaped-tpdf`、`tpdf`、`none`（低レート時は自動で安全次数へ調整）
- **FP64 高精度デジタルボリューム ＆ 聴覚保護機能**：
  - `−0.5 / +0.5 dB` 微調整＋ハード上限クランプ、`SafeHeadroom` クリップ保護、**2 秒ピークホールド付き L/R dB メーター**。
  - **USB DAC 初回接続時の安全音量自動減衰（デフォルト −40 dB）** ＆ **DAC（VID:PID）別の設定・音量・PEQ プロファイル自動保存／復元**。

### 2. ハイブリッド高音質出力 ＆ UPnP AV レンダラー
- **独自 C++20 UAC2 / UAC1 USB オーディオドライバ（Linux `usbfs` 直接駆動）**：
  - Android OS ミキサーを完全バイパスし、USB-C 外部 DAC へ非同期アイソクロナス直接転送（最大 `PCM 768 kHz` / `DoP DSD256` / `Native DSD256`）。
  - **ALSA Quirks 互換テーブル＋USB 手動オーバーライド**（AltSetting・DSD パッキング・DoP 整列・最大レート上限）および厳密な DSD/DoP 不整合停止ガード（PCM へ無断フォールバックせず安全停止）。
  - **OS 省電力制御・他アプリ起動時の音切れ抜本対策**：専用デコードスレッド分離（`DecodeRingBuffer` 1000 ms）、100% ロックフリー SPSC リングバッファ（FG 300 ms / BG 2500 ms 自動拡張）、軽量 48 kHz 無音キープアライブ、設定からのワンタップ **バッテリー最適化の除外** 導線、PCM 浅いアンダーラン復帰、xHCI ストール監視ウォッチドッグ（4.5 秒）、終了時カーネルドライバ再接続（`USBDEVFS_CONNECT`）、Android ADPF（API 31+）保護を搭載。
  - 1 秒周期ライブテレメトリ（直近 60 秒＋2 セッション履歴）と実機診断ログ `.txt` 保存／共有機能を搭載。
- **Android DAP 内蔵 DAC 対応（FiiO DAP / Cayin N7 / Sony NW-WM1AM2 等）**：
  - **FiiO HiFi プレーヤー ネイティブ DSD プロトコル対応**：FiiO 公式サードパーティ仕様を自動検出し、内蔵 DAC から **Native DSD64 / DSD128 / DSD256**（44.1 kHz 系自動固定・開始前無音プリロール＆終了時コサインフェードアウト＋無音テール・シームレス曲切替）および端末対応上限までの高レート PCM（最大 384 / 768 kHz）を出力します。
  - 一般的な Android DAP でも OS 側 DTA（SRC バイパス）を通過する標準 `AudioTrack`（最大 176.4 / 192 kHz・250 ms 安定バッファ・Android 9〜11 `Float32` ＆ 16-bit フォールバック対応・ストール自動復旧付き）に対応。
- **軽量 UPnP AV レンダラー内蔵**：
  - BubbleUPnP / mconnect 等から Qobuz・TIDAL ハイレゾ音源を 8 MB RAM 先読み経由で 64-bit DSP＋独自 UAC2 出力（稼働中は内蔵プレーヤーと排他制御）。

### 3. ローカル ＆ NAS（SMB2 / SMB3）統合音楽プレーヤー ＆ 3 タブ UI
- **`HOME` / `CORE` / `PLAYER` の 3 タブ構成 ＆ ライト／ダークテーマ**：
  - **新 `HOME` タブ**：端末内完結の軽量再生履歴から **`クイック再開`・`最近よく聴く曲`・`あなたへのおすすめ`・`プレイリスト`・`最近追加したアルバム`・`Hi-Res / DSD セレクション`** を提案。各アイテムの `⋮` からアルバム移動や再生リスト追加ができます。
  - **`CORE` タブ**：出力・音量・音質設定（Organic Engine / 変換設定 / 全画面 PEQ / 全画面 DSP）をすっきり集約。
  - **`PLAYER` タブ**：`アルバム`（2〜6 列ピンチ可変）・`アーティスト`・`曲`・`フォルダ`・`プレイリスト`（M3U8/M3U 読込・書出・上書き保存対応）。`アルバム` / `アーティスト` / `曲` の上部には **スリムなフォルダ階層フィルターバー** を備え、目的のフォルダへ素早く絞り込めます。
  - 透明感あるパステル調 **ライトモード（既定）** とオーディオ機器風 **ダークモード** をいつでも切替可能。
- **ネイティブ C++ デコーダ・DSD（DSF / DFF）・CUE シート・メタ情報編集**：
  - **FLAC**（16/24/32-bit・ID3v2 前置対応）・**WAV**（PCM / Float・`JUNK`/`bext`/`LIST` 対応）・**AIFF / AIFC**・**DSF / DFF（DSD64〜256 ネイティブ再生＆緑色 `DSD` バッジ）**・**MP3 / M4A (AAC / ALAC) / OGG / OPUS** に対応。
  - **CUE シート完全対応**（外部 `.cue` ＆ FLAC 埋め込み `CUESHEET`・文字コード自動判定・サンプル精度区切り再生）。
  - **SMB2 / SMB3 ＆ ローカル SAF 埋め込みタグ高速読込**（`????` 文字化けタグの自動修復フォールバック対応）＋ローカル音声ファイルへの **メタ情報直接編集** 機能。
  - **複数ローカルフォルダ ＆ 複数 NAS（SMB2 / SMB3）統合管理**：LAN 自動検出・Keystore AES-256-GCM 暗号化・フォルダ内ジャケット画像自動反映・8 MB RAM 先読み・NDJSON インデックスキャッシュ。
- **進化した Now Playing（歌詞・再生リスト・RTA＋EQ・信号詳細）**：
  - ジャケットを柔らかくブラーさせた背景と滑らかなブラー発光シークバーを採用。
  - **同期歌詞表示**：同一フォルダの `.lrc` ファイルや音声ファイル埋め込み歌詞を最優先で読み込み、ローカルにない場合はオンライン（LRCLIB）からフル版を自動取得＆キャッシュ。歌詞行タップで該当時刻へシークできます。
  - **右スワイプで再生リスト（キュー）画面へ遷移**：同じブラー背景のまま曲の順番入れ替え（`↑`/`↓`）・削除（`✕`）・タップ再生が可能（上部 `ー ・` / `・ ー` インジケーター表示、`HOME` / `PLAYER` の `⋮` から追加可能）。
  - **波形アイコンで 32 バンド RTA＋64-bit EQ カーブ重畳表示**、ジャケットタップで **`出力・DSP 詳細`（INPUT / BITRATE / OUTPUT / FILTER / ORGANIC / PRE-DSP 等）** を確認可能。任意で有効化できる **ロック画面全画面ジャケット表示**（`設定 → 表示と操作`、既定 OFF）も搭載。

---

## 動作要件

- **OS**：Android 9.0（API 28）以降
- **アーキテクチャ**：64-bit ARM（`arm64-v8a`・16 KB ページサイズ対応）
- **出力機器**：USB-C 外部 DAC（UAC2 / UAC1）、Android DAP 内蔵 DAC（DTA 対応機）、Bluetooth / 本体出力

---

## インストール ＆ アップデート方法

1. [Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest) から最新の `AurallisCore-Android-v1.3.1.apk` を Android 端末へダウンロードしてインストールしてください。
2. 既に旧バージョンをお使いの場合は、起動時のアップデート通知ダイアログまたは **左上 `≡` → `アプリ情報・アップデート`** から直接ダウンロード・上書き更新できます（フォルダ・NAS 登録・お気に入り・プレイリスト・PEQ プリセット・各種 DSP 設定はそのまま引き継がれます）。

> **ご注意（聴覚保護・省電力設定について）**
> - ハードウェアボリューム非搭載のドングル DAC（Questyle M15 等）を初めて接続した場合、安全のため自動で音量が −40 dB へ下げられます（`設定 → 音量と保護` から設定変更可能）。再生前に必ず音量上限をご確認ください。
> - 端末メーカー独自の強い省電力制御が働く環境では **`設定 → バッテリー最適化の除外`** を設定することで、Direct USB / DSD 再生時でもより安定して再生できます。

---

## 開発者支援（BOOTH）

**Aurallis Core for Android** は GNU GPLv3 の下で全フィルター・全モジュレーター・Aurallis Organic Engine・独自 UAC2 ドライバ・UPnP レンダラー・SMB NAS 機能を完全無料・オープンソースとして公開しています。

もし日々のリスニングで気に入っていただけた場合、**BOOTH** からの任意のご支援は今後の新機能開発・検証用 USB DAC の確保・品質向上の大きな励みになります。

- **BOOTH（開発者支援ページ）**：https://hamu-aurallis.booth.pm/

アプリ内の **左上 `≡` → `アプリ情報・アップデート`** からもいつでも開くことができます。

---

## 関連リンク ＆ ライセンス

- **Windows 版 Aurallis Core**：https://github.com/hamu-Aurallis/AurallisCore
- **ライセンス**：GNU General Public License v3.0（[LICENSE](LICENSE)）
- **DSD** is a registered trademark of Sony Group Corporation.
