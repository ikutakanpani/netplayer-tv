# 第三者のソフトウェアの表示

このプロジェクト自身のライセンスは Apache License 2.0（[LICENSE](LICENSE)）。
ここには、取り込んだ・使っている第三者の部品を書く。第三者の部品は、それぞれ元のライセンスのままで、このリポジトリのライセンスでは上書きしない。

ライセンスの全文は [licenses/](licenses/) にある。

| ファイル | 中身 | 出どころ |
|---|---|---|
| `licenses/Apache-2.0.txt` | Apache License 2.0 | https://www.apache.org/licenses/LICENSE-2.0.txt |
| `licenses/LGPL-2.1.txt` | GNU Lesser General Public License 2.1 | https://www.gnu.org/licenses/old-licenses/lgpl-2.1.txt |
| `licenses/BouncyCastle.txt` | Bouncy Castle のライセンス（MIT の文。著作権表示つき） | `bcprov-jdk18on-1.85.jar` の `META-INF/LICENSE.md` |
| `licenses/SLF4J.txt` | SLF4J のライセンス（MIT の文。著作権表示つき） | `slf4j-api-2.0.17.jar` の `META-INF/LICENSE.txt`（`slf4j-nop` のものと同じ） |

使い方の言葉:

- **写したまま**: 上流のファイルを、1 バイトも変えずにリポジトリに置いた
- **写して直した**: 上流のファイルを写し、手を入れた。直した点はファイルの見出しの下の「変更の記録」に書いてある
- **依存として取り込み**: リポジトリには入れない。ビルドのとき Gradle が取得し、変えずに APK に入れる
- **ビルドして静的に取り込み**: リポジトリには入れない。ソースを取得してビルドし、アプリのネイティブのライブラリにリンクする

版は 2026-12-27 の時点。上流との突き合わせも同じ日に行った。

---

## 1. リポジトリにソースが入っているもの

### 1.1 AndroidX Media3 の decoder_ffmpeg（写したもの。JNI の 1 ファイルだけ直した）

| 項目 | 内容 |
|---|---|
| 名前 | AndroidX Media3 の FFmpeg 拡張（`libraries/decoder_ffmpeg`） |
| 版 | 1.11.2（タグ `1.11.2`） |
| ライセンス | Apache License 2.0 |
| 著作権表示 | Copyright (C) 2016 / 2019 / 2021 The Android Open Source Project（各ファイルの見出し） |
| 入手先 | https://github.com/androidx/media/tree/1.11.2/libraries/decoder_ffmpeg |
| 使い方 | `jni/ffmpeg_jni.cc` だけ、写して直した（直した点は、ファイルの見出しの下の「変更の記録」: TrueHD のデコーダに、開く前に、周波数とチャンネル数を教える）。ほかは写したままで、上流のタグ 1.11.2 の同じファイルと、バイト単位で一致する |

| リポジトリの中の場所 | 上流での場所（`libraries/decoder_ffmpeg/src/main/` の下） |
|---|---|
| `ffmpeg-ext/java/` の `FfmpegAudioDecoder.java`、`FfmpegAudioRenderer.java`、`FfmpegDecoderException.java`、`FfmpegLibrary.java` | `java/androidx/media3/decoder/ffmpeg/` |
| `netplayer/app/src/main/java/androidx/media3/decoder/ffmpeg/` の同じ 4 ファイル | 同上 |
| `probe/app/src/main/java/androidx/media3/decoder/ffmpeg/` の同じ 4 ファイル | 同上 |
| `ffmpeg-ext/jni/ffmpeg_jni.cc` | `jni/ffmpeg_jni.cc`（写して直した） |
| `ffmpeg-ext/jni/CMakeLists.txt` | `jni/CMakeLists.txt` |
| `ffmpeg-ext/jni/build_ffmpeg.sh` | `jni/build_ffmpeg.sh` |

- Java の 4 ファイルは 3 か所にあり、3 か所とも同じ中身。ビルドに使うのは、それぞれのアプリの中の写し（`netplayer/…`、`probe/…`）。`ffmpeg-ext/java/` は控えで、Gradle からは参照していない。
- パッケージの名前（`androidx.media3.decoder.ffmpeg`）は変えていない。Media3 がクラスの名前で読み込み、JNI の側もこの名前でクラスを探すため。
- `ffmpeg_jni.cc` と `CMakeLists.txt` は、両方のアプリのビルドが参照する（`app/build.gradle.kts` の `externalNativeBuild`）。
- `build_ffmpeg.sh` は元のままの控え。実際に使うのは 1.2 節の `build_ffmpeg_arm.sh`。

### 1.2 Media3 のビルドのスクリプトを写して直したもの

| 項目 | 内容 |
|---|---|
| ファイル | `ffmpeg-ext/jni/build_ffmpeg_arm.sh` |
| 元 | AndroidX Media3 1.11.2 の `libraries/decoder_ffmpeg/src/main/jni/build_ffmpeg.sh` |
| ライセンス | Apache License 2.0（Copyright (C) 2019 The Android Open Source Project） |
| 使い方 | 写して直した。x86 と x86_64 のビルドを外し、ARM の 2 種類（armeabi-v7a、arm64-v8a）だけを作る。ほかは変えていない |

### 1.3 Media3 の TS の読み手を写して直したもの

| 項目 | 内容 |
|---|---|
| 元 | AndroidX Media3 1.11.2 の `libraries/extractor/src/main/java/androidx/media3/extractor/ts/` |
| ライセンス | Apache License 2.0（Copyright (C) 2016 The Android Open Source Project） |
| 入手先 | https://github.com/androidx/media/tree/1.11.2/libraries/extractor/src/main/java/androidx/media3/extractor/ts |
| 使い方 | 写して直した。元の見出しを残し、そのすぐ下に「変更の記録」（元のクラス、版、直した点）を書いてある |

| リポジトリの中のファイル | 元のクラス |
|---|---|
| `netplayer/app/src/main/java/io/github/ikutakanpani/netplayer/ts/BroadcastAdtsReader.java` | `AdtsReader` |
| `netplayer/app/src/main/java/io/github/ikutakanpani/netplayer/ts/BroadcastH262Reader.java` | `H262Reader` |
| `netplayer/app/src/main/java/io/github/ikutakanpani/netplayer/ts/HdmvDtsReader.java` | `DtsReader` |
| `probe/app/src/main/java/io/github/ikutakanpani/netplayer/probe/ts/BroadcastAdtsReader.java` | `AdtsReader`（`netplayer/` のものと、パッケージの名前だけが違う） |
| `probe/app/src/main/java/io/github/ikutakanpani/netplayer/probe/ts/BroadcastH262Reader.java` | `H262Reader`（同上） |

同じフォルダの `HdmvLpcmReader.java` と `HdmvTrueHdCoreReader.java` は、このプロジェクトで書き起こしたもので、第三者のコードの写しではない（ライセンスは [LICENSE](LICENSE)）。Media3 の読み手のインターフェース（`ElementaryStreamReader`、`TsPayloadReader`）を実装するので、メソッドの形と、数行の決まった書き方（トラックを作る所、バイトをためる所）は Media3 の読み手と同じになっている。`HdmvLpcmReader.java` は、見出しとチャンネルの並びの決まりを知るために FFmpeg の `libavcodec/pcm-bluray.c` を読んだが、コードは写していない。

### 1.4 Gradle のラッパー

| 項目 | 内容 |
|---|---|
| 名前 | Gradle Wrapper |
| 版 | 9.9.4（`gradle/wrapper/gradle-wrapper.properties` の指定） |
| ライセンス | Apache License 2.0（Copyright © 2015 the original authors。スクリプトの見出しと、jar の中の `META-INF/LICENSE`） |
| 入手先 | https://github.com/gradle/gradle 、 https://gradle.org/ |
| 使い方 | 写したまま（Gradle が作ったもの）。ビルドの道具で、APK には入らない |
| 場所 | `netplayer/` と `probe/` の `gradlew`、`gradlew.bat`、`gradle/wrapper/gradle-wrapper.jar`（2 か所とも同じ中身） |

`gradle-wrapper.jar` の SHA-256 は `621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8`。Gradle の公開している値（`https://services.gradle.org/distributions/gradle-9.9.4-wrapper.jar.sha256`）と一致する。

---

## 2. 依存として取り込むもの（リポジトリには入っていない）

Gradle が Maven のリポジトリ（Google、Maven Central）から取得し、変えずに APK に入れる。宣言は `netplayer/app/build.gradle.kts` と `probe/app/build.gradle.kts`。
「製品」は `netplayer/`、「試験」は `probe/`。

### 2.1 じかに宣言しているもの

| 名前（Maven の座標） | 版 | ライセンス | 入手先 | 使う所 |
|---|---|---|---|---|
| AndroidX Media3（`androidx.media3:media3-exoplayer`） | 1.11.2 | Apache-2.0 | https://github.com/androidx/media | 製品、試験 |
| AndroidX Media3（`androidx.media3:media3-datasource-okhttp`） | 1.11.2 | Apache-2.0 | 同上 | 製品 |
| Jetpack Compose（`androidx.compose.ui:ui`、`androidx.compose.foundation:foundation`、`androidx.compose.material:material-icons-core`） | `androidx.compose:compose-bom:2026.12.00` の指定（ui と foundation は 1.13.1、material-icons-core は 1.7.8） | Apache-2.0 | https://developer.android.com/jetpack/androidx 、ソースは https://cs.android.com/androidx/platform/frameworks/support | 製品 |
| Compose for TV（`androidx.tv:tv-material`） | 1.1.0 | Apache-2.0 | 同上 | 製品 |
| AndroidX Activity（`androidx.activity:activity-compose`） | 1.13.1 | Apache-2.0 | 同上 | 製品 |
| AndroidX Lifecycle（`androidx.lifecycle:lifecycle-runtime-compose`、`lifecycle-viewmodel-compose`） | 2.11.1 | Apache-2.0 | 同上 | 製品 |
| kotlinx.coroutines（`org.jetbrains.kotlinx:kotlinx-coroutines-android`） | 1.10.2 | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines | 製品 |
| OkHttp（`com.squareup.okhttp3:okhttp`） | 5.5.1 | Apache-2.0 | https://github.com/lysine-dev/okhttp | 製品 |
| codelibs/jcifs（`org.codelibs:jcifs`） | 3.0.6 | **LGPL-2.1**（3 章） | https://github.com/codelibs/jcifs/tree/jcifs-3.0.6 | 製品、試験 |
| SLF4J（`org.slf4j:slf4j-nop`） | 2.0.17 | MIT（`licenses/SLF4J.txt`） | https://www.slf4j.org/ 、 https://github.com/qos-ch/slf4j | 製品、試験 |

### 2.2 ほかの部品が連れてくるもの（推移的な依存）

版は Gradle の解決による（かっこの中は、連れてくる側の宣言）。

| 名前 | 版 | ライセンス | 入手先 | 連れてくる側 |
|---|---|---|---|---|
| AndroidX Media3 のそのほか（common、container、database、datasource、decoder、extractor） | 1.11.2 | Apache-2.0 | https://github.com/androidx/media | media3-exoplayer |
| AndroidX のそのほか（compose の runtime・animation、core、lifecycle、collection、savedstate など） | Gradle の解決による | Apache-2.0 | https://developer.android.com/jetpack/androidx | Compose、Media3 ほか |
| Kotlin の標準ライブラリ（`org.jetbrains.kotlin:kotlin-stdlib`） | Gradle の解決による | Apache-2.0 | https://github.com/JetBrains/kotlin | Kotlin で書いた部品のすべて |
| kotlinx.coroutines（core） | Gradle の解決による（宣言は 1.10.2） | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines | kotlinx-coroutines-android、Compose |
| kotlinx.serialization（core） | Gradle の解決による | Apache-2.0 | https://github.com/Kotlin/kotlinx.serialization | AndroidX（lifecycle、savedstate） |
| Okio（`com.squareup.okio:okio`） | Gradle の解決による（OkHttp 5.5.1 の宣言は 3.18.1） | Apache-2.0 | https://github.com/lysine-dev/okio | OkHttp |
| Guava（`com.google.guava:guava`） | Gradle の解決による（android 版） | Apache-2.0 | https://github.com/google/guava | Media3（media3-common） |
| JSpecify、JetBrains annotations | Gradle の解決による | Apache-2.0 | https://github.com/jspecify/jspecify 、 https://github.com/JetBrains/java-annotations | AndroidX（JSpecify）、Kotlin と kotlinx.coroutines（annotations） |
| Bouncy Castle（`org.bouncycastle:bcprov-jdk18on`） | 1.85（jcifs 3.0.6 の宣言） | Bouncy Castle Licence（MIT の文。`licenses/BouncyCastle.txt`） | https://www.bouncycastle.org/ 、 https://github.com/bcgit/bc-java | jcifs（暗号の処理） |
| SLF4J（`org.slf4j:slf4j-api`） | Gradle の解決による（slf4j-nop 2.0.17 の宣言は 2.0.17） | MIT（`licenses/SLF4J.txt`） | https://www.slf4j.org/ | jcifs、slf4j-nop |
| Public Suffix List（OkHttp が持つデータ。`assets/PublicSuffixDatabase.list`） | OkHttp 5.5.1 に入っている版 | Mozilla Public License 2.0（https://mozilla.org/MPL/2.0/） | 元の形は https://publicsuffix.org/list/public_suffix_list.dat | OkHttp（Guava も同じ一覧を持つ） |

著作権表示:

- Bouncy Castle: Copyright (c) 2000-2026 The Legion of the Bouncy Castle Inc. (https://www.bouncycastle.org)
- SLF4J: Copyright (c) 2004-2022 QOS.ch Sarl (Switzerland)
- そのほかは、それぞれのソースの見出しにある

### 2.3 コンパイルのときだけ使うもの（APK に入らない）

| 名前 | 版 | ライセンス | 入手先 |
|---|---|---|---|
| AndroidX Annotation（`androidx.annotation:annotation`） | 1.9.1 | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| Checker Framework の注釈（`org.checkerframework:checker-qual`） | 3.42.0 | MIT | https://github.com/typetools/checker-framework |

どちらも `compileOnly`。写した Media3 のソースが使う注釈のため。

---

## 3. LGPL の部品

LGPL の部品は 2 つ。どちらも手を入れていない。ライセンスの全文は `licenses/LGPL-2.1.txt`。

### 3.1 FFmpeg（ビルドして静的に取り込み）

| 項目 | 内容 |
|---|---|
| 名前 | FFmpeg |
| 版 | 枝 `release/6.0` のコミット `573f2b81ebd97da81def2ba762e81b0328547004`（ソースの `RELEASE` ファイルの値は 6.0.2。上流に 6.0.2 のタグはないので、コミットで示す） |
| ライセンス | GNU LGPL 2.1 以降（この構成でビルドしたとき。`--enable-gpl`、`--enable-nonfree`、`--enable-version3` は使わない） |
| 著作権表示 | Copyright (c) the FFmpeg developers（それぞれのソースの見出しにある） |
| 入手先 | https://ffmpeg.org/ 、ソースは https://github.com/FFmpeg/FFmpeg/commit/573f2b81ebd97da81def2ba762e81b0328547004 |
| 使い方 | ビルドして静的に取り込み。ライブラリは libavcodec・libavutil・libswresample、有効にするデコーダは dca（DTS）、mp3（MPEG 音声の Layer 1〜3）、truehd（Dolby TrueHD）の 3 つ。Media3 の `ffmpeg_jni.cc`（1.1 節。1 か所直したもの）と一緒に `libffmpegJNI.so` にリンクする |
| 変更 | していない。使ったソースは、上のコミットの中身と全ファイルが一致する |
| 場所 | リポジトリには入っていない（ソースも、ビルドした物も）。取得して `ffmpeg-ext/jni/ffmpeg/` に置く（`.gitignore` で外してある）。ビルド済みの APK を置く Release には、その APK に使ったソース一式（`ffmpeg-573f2b8-source.tar.gz`）を添える |

- 取得とビルドの手順は [ffmpeg-ext/README.md](ffmpeg-ext/README.md)。configure の引数は `ffmpeg-ext/jni/build_ffmpeg_arm.sh` に書いてあるものと、`--enable-decoder=dca --enable-decoder=mp3 --enable-decoder=truehd`。
- 静的にリンクしているが、リンクする側のソース（`ffmpeg-ext/jni/ffmpeg_jni.cc`、`CMakeLists.txt`）、FFmpeg のビルドのスクリプト、アプリ全体のソースと Gradle のビルドがこのリポジトリにある。FFmpeg を別の版や手を入れたものに差し替えて、`libffmpegJNI.so` とアプリを作り直せる。

### 3.2 codelibs/jcifs（依存として取り込み）

| 項目 | 内容 |
|---|---|
| 名前 | codelibs/jcifs |
| 版 | 3.0.6（タグ `jcifs-3.0.6`） |
| ライセンス | GNU LGPL 2.1（POM の表示。ソースの見出しは「2.1、またはそれ以降の版」） |
| 著作権表示 | それぞれのソースの見出しにある |
| 入手先 | Maven Central の `org.codelibs:jcifs:3.0.6`。ソースは https://github.com/codelibs/jcifs/tree/jcifs-3.0.6 |
| 使い方 | 依存として取り込み（SMB の接続）。Maven Central の jar をそのまま使う |
| 変更 | していない |
| 場所 | リポジトリには入っていない。宣言は `netplayer/app/build.gradle.kts` と `probe/app/build.gradle.kts`。ビルド済みの APK を置く Release には、ソース（`jcifs-3.0.6-sources.jar`。Maven Central のもの）を添える |

- アプリ全体のソースと Gradle のビルドがこのリポジトリにある。`app/build.gradle.kts` の jcifs の行を別の版や自分でビルドした jar に替えて、アプリを作り直せる。
- 製品のアプリは、縮小・難読化（R8）をかけていない。

---

## 4. ビルドに使う道具（リポジトリにも APK にも入らない）

Android Gradle Plugin 9.5.3、Kotlin の Compose のコンパイラプラグイン 2.2.10、Android NDK 27.2.12479018、CMake 3.22.1、JDK。それぞれのライセンスに従って、各自で入手する。
