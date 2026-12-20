# Aurallis Core for Android

**日本語** | **[English](README.en.md)**

[![Version](https://img.shields.io/badge/release-v1.2.0-d4b06c?style=flat-square)](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/tag/v1.2.0)
[![Platform](https://img.shields.io/badge/platform-Android%209.0%2B%20arm64--v8a-1b2434?style=flat-square)](#動作要件)
[![License](https://img.shields.io/badge/license-GPLv3-34d399?style=flat-square)](LICENSE)
[![Precision](https://img.shields.io/badge/DSP-64--bit%20FP64-7ab2f5?style=flat-square)](#主な機能)
[![BOOTHで支援](https://img.shields.io/badge/support-BOOTH-fc4d50?style=flat-square)](https://hamu-aurallis.booth.pm/)

**64-Bit FP64 ARM64 NEON オーディオ DSP エンジン ＆ 独自 UAC2 USB オーディオドライバ内蔵音楽プレーヤー（GNU GPLv3）**

Windows 版 [Aurallis Core](https://github.com/hamu-Aurallis/AurallisCore) の 64-bit 浮動小数点（FP64）アップサンプリング・リアルタイム DSD 変調・出力段アナログモデリング **Aurallis Organic Engine**・12 バンド パラメトリック EQ・ITU-R BS.1770-4 ラウドネス・ノーマライゼーションを Android（`arm64-v8a` / Android 9.0+ / 16 KB ページ対応）へ移植し、OS ミキサーを完全バイパスする独自 UAC2 USB オーディオドライバ、ローカル＋NAS（SMB2/SMB3）音楽プレーヤー、軽量 UPnP AV レンダラーを統合したアプリです。

> **最新正式リリース**：**`v1.2.0`**（[Releases から APK をダウンロード](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest)）
>
> `v1.2.0` では、Windows 版 v1.4.0 準拠の**透明感あるライトモード（既定）**、64-bit FP64 **ラウドネス・ノーマライゼーション（曲ごと／動的 2 モード）**、他アプリ起動時・スリープ時の**音切れ抜本対策**、PEQ の視認性刷新、16:9 画面対応、アルバム `Hi-Res` 判定精度強化を搭載しました。

---

## スクリーンショット

| ライブラリ（2〜6列・Hi-Res 表示） | Now Playing（ライトモード） | Now Playing（ダークモード・RTA＋EQ） |
| :---: | :---: | :---: |
| <img src="docs/screenshots/player_library.png" width="230" alt="Aurallis Core Player Library" /> | <img src="docs/screenshots/now_playing.png" width="230" alt="Now Playing Light Mode" /> | <img src="docs/screenshots/now_playing_rta.png" width="230" alt="Now Playing Dark Mode RTA and EQ Curve" /> |

| ホーム（ライトモード・出力・音量・音質） | Aurallis Organic Engine | 12バンド FP64 PEQ（縮小表示） |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_console.png" width="230" alt="Home Console Light Mode" /> | <img src="docs/screenshots/home_organic.png" width="230" alt="Aurallis Organic Engine" /> | <img src="docs/screenshots/peq_dsp.png" width="230" alt="12-Band FP64 PEQ" /> |

<details>
<summary>その他のスクリーンショット（ラウドネス・ノーマライゼーション / ダークモード・ホーム）</summary>
<br />

| ラウドネス・ノーマライゼーション（BS.1770-4） | ホーム（ダークモード） |
| :---: | :---: |
| <img src="docs/screenshots/dsp_loudness.png" width="230" alt="Loudness Normalization DSP" /> | <img src="docs/screenshots/home_console_dark.png" width="230" alt="Home Console Dark Mode" /> |

</details>

---

## 主な機能

### 1. 64-Bit FP64 ARM64 NEON DSP エンジン（`-O3 -fno-fast-math`）
- **Aurallis Organic Engine（PC 版準拠デッキ ＆ 視覚表示）**：
  - `aura-tube-warm`（**ST-300B SET 真空管**）／`aura-tube-rich`（**KT88 パワー真空管**）／`aura-classa-pure`（**純 A 級半導体アンプ**）の 3 トポロジーを 64-bit FP64 で精密エミュレーション。
  - ホームの音質設定パネルに適用中トポロジーのリアルタイム発光ミニロゴを表示し、タップでパネル内展開（`TUBE/BIAS`, `IRON/BODY`, `H2↔H3` 精密スライダー＋推奨スイートスポット帯＋`質感 ON / フラット` 切替）。
- **12 バンド FP64 パラメトリック EQ ＆ Pre-DSP**：
  - 常時表示の **リアルタイム周波数特性カーブ**（20 Hz〜20 kHz 対数軸・±12 dB・合成曲線＆選択バンド強調＆タップ選択ノード）。
  - デフォルト **縮小表示**（選択バンド＋プリアンプのみをすっきり表示／ワンタップで全 12 バンド表示切替・状態永続化）。操作頻度の高い項目と補助項目（`フラット` / `値をリセット` / `プリアンプ`）の視覚的メリハリを最適化し、調整済みバンドにはインジケーターを表示します。
  - **かんたんEQ（12 種＋フラット(OFF)）**：`Harman ライク` / `POPS` / `ロック` / `ボーカル` / `ジャズ` / `クラシック` / `アコースティック` / `EDM / エレクトロ` / `ディープベース` / `ハイレゾ・エアリー` / `リラックス` / `小音量リスニング` をミニ波形プレビュー付きで即座に適用（自動プリアンプ保護付き）。
  - **マイプリセット（10 枠保存）**、`フラット`（dB のみ 0 dB 化）と `値をリセット`（Hz / Q 含む完全初期化）の分離、**BS2B / ITD 高度クロスフィード**、**ISO 226 ダイナミック・ラウドネス**、**NOS DAC 逆 Sinc 高域補償**、L/R バランス、極性反転（180°）。
- **64-bit FP64 ラウドネス・ノーマライゼーション（ITU-R BS.1770-4 / EBU R128）**：
  - **曲ごと（一定）**（既定）：曲単位の固定ゲイン補正により、1 曲の中のダイナミクス（強弱）を損なわずアルバム・楽曲間の音量差を自然に揃えます（キャッシュ → ReplayGain / R128 タグ → ネイティブ C++ 高速多点 BS.1770-4 解析の順で瞬時適用、シーク不可な UPnP ストリームでは自動で動的モードへフォールバック）。
  - **動的（リアルタイム）**：入力音源をリアルタイムに BS.1770-4 K 特性測定し、UPnP ストリームを含むあらゆる音源の音量を滑らかに一定化します。
  - `-23 EBU` / `-16 標準` / `-14 配信` / `-11 大きめ` プリセット＋目標ラウドネス（`-24`〜`-6 LUFS`）スライダーを搭載。
- **アップサンプリング ＆ モジュレーション**：
  - フィルター：`aura-dpss-gauss-*` / `aura-apod-minimax-*` / `aura-hires-clean-Inter` / `aura-analog-*`（直線・中間・最小位相／非 LTI 適応過渡フィルター）
  - リアルタイム DSD 変調：軽量 `SDM7` / `SDM5`（DSD128 / DSD256 は 2 コア並列変調対応）、**DSD ベースレート系統設定（自動 / 44.1 kHz 系固定 / 48 kHz 系固定）** 搭載
  - PCM ノイズシェーパー：`shaper-15 / 9 / 5`、`shaped-tpdf`、`tpdf`、`none`（低レート時は自動で安全次数へ調整）
- **FP64 高精度デジタルボリューム ＆ 聴覚保護機能**：
  - `−0.5 / +0.5 dB` 微調整＋ハード上限クランプ、`SafeHeadroom` クリップ保護、**2 秒ピークホールド付き L/R dB メーター**。
  - **USB DAC 初回接続時の安全音量自動減衰（デフォルト −40 dB）** ＆ **DAC（VID:PID）別の設定・音量プロファイル自動保存／復元**。

### 2. ハイブリッド高音質出力 ＆ UPnP AV レンダラー
- **独自 C++20 UAC2 / UAC1 USB オーディオドライバ（Linux `usbfs` 直接駆動）**：
  - Android OS ミキサーを完全バイパスし、USB-C 外部 DAC へ非同期アイソクロナス直接転送（最大 `PCM 768 kHz` / `DoP DSD256` / `Native DSD256`）。
  - **ALSA Quirks 互換テーブル＋USB 手動オーバーライド**（AltSetting・DSD パッキング・DoP 整列・最大レート上限）および厳密な DSD/DoP 不整合停止ガード（PCM へ無断フォールバックせず安全停止）。
  - **OS 省電力制御・他アプリ起動時の音切れ抜本対策**：専用デコードスレッド分離（`DecodeRingBuffer` 1000 ms）、100% ロックフリー SPSC リングバッファ（FG 300 ms / BG 2500 ms 自動拡張）、内蔵スピーカー向け軽量 48 kHz 無音キープアライブ（OS によるバックグラウンド凍結を防止）、設定からのワンタップ **バッテリー最適化の除外** 導線、PCM 浅いアンダーラン復帰、xHCI ストール監視ウォッチドッグ（4.5 秒）、終了時カーネルドライバ再接続（`USBDEVFS_CONNECT`）、Android ADPF（API 31+）保護を搭載。
  - 1 秒周期ライブテレメトリ（直近 60 秒＋2 セッション履歴）と実機診断ログ `.txt` 保存／共有機能を搭載。
- **Android DAP 内蔵 DAC 対応（Cayin N7 / Sony NW-WM1AM2 等）**：
  - OS 側 DTA（SRC バイパス）を通過する標準 `AudioTrack`（最大 176.4 / 192 kHz・250 ms 安定バッファ・Android 9〜11 `Float32` ＆ 16-bit フォールバック対応・ストール自動復旧付き）。
- **軽量 UPnP AV レンダラー内蔵**：
  - BubbleUPnP / mconnect 等から Qobuz・TIDAL ハイレゾ音源を 8 MB RAM 先読み経由で 64-bit DSP＋独自 UAC2 出力（稼働中は内蔵プレーヤーと排他制御）。

### 3. ローカル ＆ NAS（SMB2 / SMB3）統合音楽プレーヤー ＆ テーマ UI
- **透明感あるライトモード（既定） ＆ オーディオ機器風ダークモード**：
  - 空のような開放感を持つパステル調のボケ背景＋すりガラスカードを採用した **ライトモード** を既定テーマとして搭載（`設定 → 表示・テーマ` からいつでもダークモードへ切替可能）。
  - 16:9 や縦幅の短いディスプレイではホーム画面が自動で縦スクロール可能になり、音量・音質設定の文字が見切れることなく快適に操作できます。
- **ビット厳密ネイティブ C++ デコーダ ＆ 高精度 Hi-Res 判定**：
  - **FLAC**（16/24/32-bit・ID3v2 ヘッダ付き対応）・**WAV**（PCM / Float・`JUNK`/`bext`/`LIST` チャンク対応）・**AIFF / AIFC**・**DSF / DFF（DSD64〜256）**、および標準 **MP3 / M4A (AAC / ALAC) / OGG / OPUS** に対応。
  - アルバム一覧の `Hi-Res` バッジ（24-bit 以上／48 kHz 超／DSD）を高速ヘッダ解析＋バックグラウンド自動補完で正確に反映します。
- **複数ローカルフォルダ ＆ 複数 NAS（SMB2 / SMB3）統合管理**：
  - LAN 自動検出（mDNS＋ポートスキャン）・共有フォルダ参照・任意 IP / ホスト名接続（パスワードは Android Keystore AES-256-GCM 暗号化）。
  - **フォルダ内画像ファイル（`cover.jpg` / `folder.jpg` / 任意の画像）の自動ジャケット反映**、8 MB RAM 先読みキャッシュ、数万曲規模対応の NDJSON インデックスキャッシュ。
- **5 ビュー構成 ＆ すっきりしたナビゲーション**：
  - 左上 `≡` メニューから `アルバム`（ピンチ操作＆設定で **2〜6 列可変グリッド**）／`アーティスト`／`曲`／`フォルダ`（ルート起点の階層ツリー）／`プレイリスト`（お気に入り＋カスタムプレイリスト＋**M3U8 / M3U 読込・出力・上書き保存**）へ直行。各種設定は検索付き **`設定` 画面** へ集約。
- **Now Playing（RTA ＋ EQ カーブオーバーレイ）**：
  - 右上の波形アイコンタップで、薄く背景に残したジャケット上に **リアルタイム 32 バンド RTA スペアナ＋64-bit EQ カーブ** を重ねて表示（ジャケット上部から `かんたんEQ` / `マイプリセット` を直接切替可能）。
  - お気に入り右隣にワンタップ **プレイリスト追加（`＋`）** ボタン、上スワイプ／`⌃ 音量・音質` でクイック設定シートを展開。起動ごとの自動アップデート確認＆新バージョン通知ダイアログ対応。

---

## 動作要件

- **OS**：Android 9.0（API 28）以降
- **アーキテクチャ**：64-bit ARM（`arm64-v8a`・16 KB ページサイズ対応）
- **出力機器**：USB-C 外部 DAC（UAC2 / UAC1）、Android DAP 内蔵 DAC（DTA 対応機）、Bluetooth / 本体出力

---

## インストール ＆ アップデート方法

1. [Releases](https://github.com/hamu-Aurallis/AurallisCore-Android/releases/latest) から最新の `AurallisCore-Android-v1.2.0.apk` を Android 端末へダウンロードしてインストールしてください。
2. 既に旧バージョンをお使いの場合は、起動時のアップデート通知ダイアログまたは **左上 `≡` → `アプリ情報・アップデート`** から直接ダウンロード・上書き更新できます（フォルダ・NAS 登録・お気に入り・プレイリスト・PEQ プリセット・各種 DSP 設定はそのまま引き継がれます。`v1.2.0` 初回起動時は新しいライトモードで開始します）。

> **ご注意（聴覚保護・省電力設定について）**
> - ハードウェアボリューム非搭載のドングル DAC（Questyle M15 等）を初めて接続した場合、安全のため自動で音量が −40 dB へ下げられます（`設定 → 音量と保護` から設定変更可能）。再生前に必ず音量上限をご確認ください。
> - `v1.2.0` で他アプリ起動時・スリープ時の音切れ対策を大幅に強化しましたが、端末メーカー独自の強い省電力制御が働く環境では **`設定 → バッテリー最適化の除外`** を設定することで、Direct USB / DSD 再生時でもより安定して再生できます。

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
