# NetPlayer（netplayer-tv）

NetPlayer is a simple network video player for Android-based TV devices. It plays unprotected files on a home NAS over SMB or WebDAV, using the device's hardware video decoders (up to 4K).
Main targets are broadcast recordings in MPEG-TS (interlaced, high bitrate), MP4 and M2TS. It cannot play protected (scrambled or DRM) content.
Tested on one device only: Fire TV Stick 4K Max (2nd generation, Fire OS 8). Prebuilt APKs, together with the corresponding FFmpeg and jcifs sources, are on the Releases page.
The app UI and the documents are in Japanese. This is a personal project and is not affiliated with Amazon.

## 何のアプリか

Android ベースの TV（テレビ用の Android 系の端末）向けの、簡素なネットワーク動画プレーヤー。
家の中の NAS に置いた動画ファイルを、SMB か WebDAV で直接読んで再生する。

- サーバを登録し、フォルダをたどり、ファイルを選んで再生する。それだけに絞ってある。
- 映像の復号は、端末のハードウェアデコーダだけを使う。ハードウェアデコードで動く範囲で、4K（3840×2160）まで。
- 主な対象は、放送の録画の MPEG-TS（インターレース、高ビットレート）と、MP4、M2TS。
- 画面の表示は日本語だけ。

設計と、実機で確かめた結果は [SPEC.md](SPEC.md)（仕様書）にある。

## できること

- SMB（SMB 2.0.2〜3.1.1）と WebDAV（http / https、Basic 認証）のサーバを手で登録して、ファイルを再生する
- 入れ物: MPEG-TS（188 バイトのパケット）、M2TS（192 バイトのパケット）、MP4
- 映像: MPEG-2 の 1080i、H.264 の 1080p、HEVC の 2160p（HDR10）を実機で確かめた。端末のハードウェアデコーダが扱える範囲に限る
- 音声:
  - AAC は端末のデコーダで鳴らす
  - DTS、DTS-HD、MPEG 音声の Layer 2（MP2）、MKV などの中の Dolby TrueHD は、アプリに同梱するデコーダ（FFmpeg の dca・mp3・truehd）で鳴らす
  - TS に入った Opus は、アプリが取り出して、端末のデコーダで鳴らす
  - M2TS の LPCM は、アプリが読んでそのまま出す
  - Dolby の AC-3、E-AC-3 は端末まかせ。端末にデコーダがあれば鳴る（保証しない）
- 続きから再生、連続再生、音声の切り替え、表示のフレームレートを素材に合わせる切り替え
- 音量ブースト（再生中のメニューで +6dB・+12dB。ファイルごとに覚える。上限を超える分はリミッターが抑え、音を割らない）。端末が 5.1ch の PCM をそのまま出せないときは、5.1ch・7.1ch をアプリの中で 2ch に混ぜる
- サーバのパスワードは、端末の Android Keystore の鍵で暗号化して保存する
- 新しい版が公開されたら起動時の画面で知らせ、アプリの中から更新する（下の「更新」）

## できないこと

- **保護のかかったコンテンツは再生できない。** このアプリは、暗号化されていないファイルを読んで再生するだけ。保護を外す機能（放送のスクランブルの解除、BD の AACS の復号、DRM の処理）はないし、作らない。
- 字幕は出ない（放送の字幕、BD の字幕、外部の字幕ファイルのどれも）。
- ソフトウェアでの映像の復号、アプリの中でのデインターレースはしない。インターレースの映り方は端末まかせで、機種によって変わる。
- Dolby TrueHD そのものは復号しない（M2TS では、中に入っている AC-3 を端末のデコーダで鳴らす）。MPEG Audio Layer II は、動作を確かめた機種にデコーダがなく、鳴らない。
- Dolby Vision は対象外。
- SMB1 は使わない。SMB1 にしか対応していない NAS にはつながらない。
- WebDAV は、Digest 認証と自己署名の証明書のサーバにつながらない。
- SMB と WebDAV 以外（DLNA、NFS、FTP など）は対象外。サーバを自動で探す機能はない。
- 作品の一覧やポスターを集める機能、サーバ側での変換、倍速再生、プレイリスト、ファイルの書き込み・削除はない。

対象の形式の細かい表は SPEC.md の 4 章、既知の制約は 18 章。

## 動作を確かめた機種

- 動作を確かめたのは、**Fire TV Stick 4K Max 第 2 世代（Fire OS 8）** の 1 機種だけ。
- ほかの機種は未確認。同じ APK が入る端末でも、映像が正しく映るかは機種ごとに確かめるしかない。
- アプリの条件: minSdk 28（Android 9 相当）。ABI は armeabi-v7a と arm64-v8a（arm64-v8a はビルドできただけで、実機では動かしていない）。
- Vega OS の端末では動かない（Android のアプリが動かない）。
- このプロジェクトは個人のもので、Amazon とは関係がない。Amazon が作ったものでも、認めたものでもない。機種と OS の名前は、動作を確かめた機種の事実として書いている。

## 構成

| 場所 | 中身 |
|---|---|
| `netplayer/` | 製品のアプリ（Kotlin、Jetpack Compose for TV、AndroidX Media3）。パッケージ名は `io.github.ikutakanpani.netplayer`。`netplayer/design/icon/` は、アイコンの元の絵（ビルドには使わない） |
| `probe/` | 計測用の試験アプリと、補助のスクリプト（下の「試験アプリ」） |
| `ffmpeg-ext/` | DTS の復号に使う材料。AndroidX Media3 の FFmpeg 拡張の写しと、FFmpeg のビルドのスクリプト。FFmpeg のソースは入っていない（[ffmpeg-ext/README.md](ffmpeg-ext/README.md)） |
| `scripts/fetch-ffmpeg.sh` | FFmpeg のソースを決まったコミットで取得し、ビルドするスクリプト |
| `SPEC.md` | 仕様書。設計の理由、実機で確かめた結果、既知の制約 |
| `LICENSE` | このプロジェクトのライセンス（Apache License 2.0） |
| `THIRD-PARTY-NOTICES.md`、`licenses/` | 第三者の部品の表示と、ライセンスの全文 |
| `env.sh` | 開発者の環境の例（下の「ビルド」） |

## ビルド

### 要るもの

| 道具 | 版 |
|---|---|
| ホスト | bash と make の動く Linux か macOS（FFmpeg のビルドに要る）。確かめたのは Linux（x86_64）だけ |
| git | FFmpeg の取得に使う |
| JDK | 21 |
| Android SDK | プラットフォーム API 37.2（`platforms;android-37.2`。`netplayer/` の compileSdk）、build-tools（開発では 36.0.0）、platform-tools（adb） |
| Android NDK | 27.2.12479018（`ndk;27.2.12479018`） |
| CMake | 3.22.1（`cmake;3.22.1`。SDK のもの） |

Gradle は、同梱のラッパー（`gradlew`）が取得する。依存のライブラリも Gradle が取得する。

### 手順

リポジトリの最上位で実行する。

1. SDK の場所を示す。環境変数 `ANDROID_HOME` を設定するか、`netplayer/local.properties` に `sdk.dir=<SDK の場所>` と書く（`local.properties` はリポジトリに入っていない。各自で作る）。JDK は `JAVA_HOME` か `PATH` で示す。

2. FFmpeg を取得してビルドする。

   ```sh
   scripts/fetch-ffmpeg.sh --build
   ```

   - FFmpeg のソースを `ffmpeg-ext/jni/ffmpeg/` に取得し（コミットで固定）、DTS・MPEG 音声・TrueHD のデコーダ（dca、mp3、truehd）だけを有効にして、ARM の 2 種類の静的なライブラリを作る。
   - NDK の場所は、`ANDROID_NDK_HOME` があればそれ、なければ `$ANDROID_HOME/ndk/27.2.12479018`。このスクリプトは `local.properties` を読まないので、どちらかの環境変数が要る。
   - `--build` を付けなければ、取得だけ。すでに取得してあれば、コミットが合っているかを確かめるだけ。
   - 手で進めるときの手順と、引数の意味は [ffmpeg-ext/README.md](ffmpeg-ext/README.md)。
   - これを先に済ませないと、次の Gradle のビルドは通らない（静的なライブラリとヘッダがないため）。

3. アプリをビルドする。

   ```sh
   cd netplayer && ./gradlew assembleDebug
   ```

   できるもの: `netplayer/app/build/outputs/apk/debug/app-debug.apk`

- できるのはデバッグ版で、ビルドした機械のデバッグ用の鍵で署名される。Releases の APK とは署名の鍵が違う。
- リリース版（`./gradlew assembleRelease`）は、署名なしの APK ができる。署名の鍵の設定を `private/keystore.properties`（各自で作る。公開していない）に置いたときだけ、その鍵で署名する。コードの縮小は入れていない。
- 署名の鍵が違う APK は、上書きで入れられない。入れ直すと、サーバの登録と再生位置が消える。
- `env.sh` は、開発者の環境の例（JDK と SDK をホームの下に置いた場合の `JAVA_HOME`、`ANDROID_HOME`、`PATH`）。使うときは、値を自分の環境に合わせて書き換えて `source env.sh` する。同じ変数をすでに設定してあれば要らない。

### 端末への入れ方

はじめに入れる方法は、adb でのサイドロードだけ。アプリのストアでは配っていない。ビルド済みの APK は Releases（https://github.com/ikutakanpani/netplayer-tv/releases）にある。自分でビルドした APK も同じ手順で入る。

1. 端末の開発者オプションで、ADB デバッグを有効にする（動作を確かめた機種では、設定のバージョン情報で機器の名前を 7 回押すと、開発者オプションが出る）。
2. PC から、ネットワーク越しに入れる。

   ```sh
   adb connect <端末の IP アドレス>:5555
   adb install -r netplayer/app/build/outputs/apk/debug/app-debug.apk
   ```

3. **入れ終えたら、端末の ADB デバッグを無効に戻す。** 有効のままだと、LAN から端末を操作できる口が開いたままになる。

### 更新

0.2.8 以降は、アプリの中から更新できる（SPEC.md の 13.1 節）。

- 新しい版が Releases に公開されると、起動時の画面のいちばん上に「更新があります」の行が出る。決定 →「更新する」で、APK を取ってきて、端末のインストールの確認の画面を出す。認めると入れ替わる。サーバの登録と続きの位置は残る。
- 端末の設定で、このアプリにアプリのインストールを許可しておく（設定の名前は端末による。「不明なアプリのインストール」「未知のアプリをインストール」など）。許可がなければ、更新のときにアプリが知らせ、設定の画面を開ける。許可を変えると、端末がアプリを一度終わらせる。
- 入れ替えのあと、アプリは自分では開き直らない。端末のホームから開き直す。
- 新しい版があるかは、起動時の画面を開いたときに、1 日に 1 回まで、自動で確かめる。**このために、アプリが GitHub（api.github.com）へ通信する。** 送るのは、アプリの名前と版だけ。設定の「更新を自動で確認する」をオフにすると、自動では通信しない（設定の「更新を確認」で、手で確かめられる）。アプリが、登録したサーバのほかへ通信するのは、この確認と、更新の APK を取ってくるときだけ。
- 入れ替えられるのは、同じ鍵で署名した APK だけ（Android の決まり）。自分でビルドして入れたアプリは、Releases の APK へは更新できない（端末が断る）。その場合は、設定で自動の確認をオフにする。
- adb で上書きして更新することも、これまでどおりできる（`adb install -r netplayer-<版>.apk`）。

## 試験アプリ（probe/）

デコーダ、表示モード、読み取りの速さなどを、部品ごとに測るためのアプリと補助のスクリプト。製品のアプリを使うだけなら要らない。

- ビルドは `cd probe && ./gradlew assembleDebug`。プラットフォーム API 36（`platforms;android-36`）が要る。SDK の場所の示し方は製品と同じ（`local.properties` は `probe/` に置く）。FFmpeg は製品と同じもの（`ffmpeg-ext/`）を使う。
- 試験アプリには、adb から URL と資格情報を受け取って再生する入口がある（外から呼べる）。**ふだん使う端末に入れたままにしない。** 計測が終わったら消す（`adb uninstall io.github.ikutakanpani.netplayer.probe`）。
- `probe/probe.sh` は、端末の接続先と検証用の資格情報を `private/` のファイルから読み、記録（端末のログの全文、画面の取り込みなど）を `private/logs/` に書く。`private/` は公開していない（`.gitignore` で外してある）。使うときは各自で作る。
  - `private/device-address`: 端末の IP アドレス（`./probe.sh connect <IP>` が書く）
  - `private/smb-credentials`: 1 行目にユーザー名、2 行目にパスワード
- SMB のパスワードは、adb のコマンドの引数として端末へ渡る。検証用の資格情報を使い、信頼できる LAN の中だけで使う。
- 記録には、端末の情報、ほかのアプリのログ、再生したファイルの名前が入る。公開しない。
- `probe/serve.mjs` は、指定したフォルダを HTTP で LAN に向けて開く（認証なし）。試験の間だけ動かす。
- `probe/probe.sh` は `env.sh` を読み込む。ほかに adb、python3（`summarize.py`）、Node.js（`serve.mjs`）を使う。
- 使い方は `probe/probe.sh` の先頭。

## ライセンス

- このプロジェクト自身のライセンスは Apache License 2.0（[LICENSE](LICENSE)）。
- 第三者の部品は、それぞれ元のライセンスのまま。部品ごとの表示は [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)、ライセンスの全文は [licenses/](licenses/)。
- リポジトリに入っている第三者のソースは、AndroidX Media3 から写したもの・写して直したもの（Apache License 2.0）と、Gradle のラッパー。
- LGPL の部品を 2 つ使っている。どちらも手を入れていない。どちらも、このリポジトリには入っていない。
  - FFmpeg: GNU LGPL 2.1 以降（GPL の部品を入れない構成でビルドする）。取得してビルドし、アプリのネイティブのライブラリに静的にリンクする
  - codelibs/jcifs（SMB のライブラリ）: GNU LGPL 2.1。ビルドのとき Gradle が取得する
- ビルドした APK を人に渡すときは、それぞれのライセンスの条件に従う（THIRD-PARTY-NOTICES.md の 3 章）。

## 特許と配布について

- リポジトリの中にあるのはソースだけ。ビルド済みの APK は Releases（https://github.com/ikutakanpani/netplayer-tv/releases）に置く。同じ Release に、その APK に使った FFmpeg のソース（コミットそのもの。変更なし）と jcifs のソースを添える。
- Releases の APK にも、上の手順でビルドした APK にも、DTS、MPEG 音声、Dolby TrueHD のデコーダ（FFmpeg の dca、mp3、truehd）が入る。音声や映像の方式には、特許がかかわることがある。このプロジェクトでは、特許の扱いを確かめていない。
- これらのデコーダを含むバイナリを、受け取った人がさらに配るときは、配る人が、特許の面を自分で確かめる必要がある。扱いは国によって違う。FFmpeg の公式の案内: https://ffmpeg.org/legal.html
- DTS、Dolby などの名前は、形式の説明に使っているだけ。それぞれの権利者の許諾や認定を受けたものではない。
- ここに書いたことは、法律の助言ではない。

## 無保証

このソフトウェアは無保証。現状のまま提供し、動作も、特定の目的に合うことも保証しない。使った結果について、作者は責任を負わない（Apache License 2.0 の 7 条と 8 条）。

## 商標

Fire TV と Fire OS は、Amazon.com, Inc. またはその関連会社の商標。そのほかの製品や形式の名前も、それぞれの持ち主の商標または登録商標。
