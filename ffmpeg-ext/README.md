# ffmpeg-ext

DTS の音声をアプリの中で復号するための材料。中身は 2 つ。

- AndroidX Media3 1.11.2 の FFmpeg 拡張（`libraries/decoder_ffmpeg`）の写し
- FFmpeg をビルドするスクリプト

FFmpeg のソースは、ここには入っていない。下の手順で取得して作る。
できあがるのは、アプリに入るネイティブのライブラリ `libffmpegJNI.so`（FFmpeg を静的にリンクしたもの）。`netplayer/` と `probe/` の両方のビルドが、このフォルダを参照する。

## 中身

| 場所 | 中身 | 上流（Media3 1.11.2）との関係 |
|---|---|---|
| `java/` の 4 ファイル | FFmpeg の音声デコーダを Media3 から使うための Java のソース | 写したまま。控えで、Gradle からは参照していない（ビルドに使うのは、各アプリの `app/src/main/java/androidx/media3/decoder/ffmpeg/` にある同じ中身の写し） |
| `jni/ffmpeg_jni.cc` | JNI のソース | 写して直した（直した点はファイルの見出しの下。TrueHD のデコーダに、開く前に、周波数とチャンネル数を教える） |
| `jni/CMakeLists.txt` | `libffmpegJNI.so` を作る CMake の定義。`jni/ffmpeg/android-libs/<ABI>/` の `.a` をリンクする | 写したまま |
| `jni/build_ffmpeg.sh` | FFmpeg をビルドするスクリプト（ARM と x86 の 4 種類） | 写したまま。控え |
| `jni/build_ffmpeg_arm.sh` | 同じスクリプトから x86 と x86_64 を外したもの。**実際に使うのはこちら** | 写して直した（直した点はファイルの見出しの下） |
| `jni/ffmpeg/` | FFmpeg のソースを置く場所 | リポジトリには入っていない（`.gitignore` で外してある） |

上流の場所: https://github.com/androidx/media/tree/1.11.2/libraries/decoder_ffmpeg

## FFmpeg の取得

使うのは、枝 `release/6.0` のコミット `573f2b81ebd97da81def2ba762e81b0328547004`（ソースの `RELEASE` ファイルの値は 6.0.2）。
上流に 6.0.2 のタグはなく、枝は先へ進むので、コミットで固定する。ソースには手を入れない。

```sh
cd ffmpeg-ext/jni
git init ffmpeg
cd ffmpeg
git remote add origin https://github.com/FFmpeg/FFmpeg.git
git fetch --depth 1 origin 573f2b81ebd97da81def2ba762e81b0328547004
git checkout FETCH_HEAD
```

git を使わないときは、同じコミットの tar を展開する。

```sh
cd ffmpeg-ext/jni
curl -L -o ffmpeg.tar.gz https://github.com/FFmpeg/FFmpeg/archive/573f2b81ebd97da81def2ba762e81b0328547004.tar.gz
mkdir ffmpeg
tar -xzf ffmpeg.tar.gz -C ffmpeg --strip-components=1
rm ffmpeg.tar.gz
```

- どちらでも、ソースの中身は同じ。
- 違うのは、ライブラリに埋め込まれる FFmpeg の版の文字列だけ（git で取得したときは `573f2b8`。tar のときは別の値になる）。動きは変わらない。

## ビルド

要るもの: Android NDK 27.2.12479018、make、bash。ホストは Linux（x86_64）で確かめた。

```sh
ffmpeg-ext/jni/build_ffmpeg_arm.sh <ffmpeg-ext の場所> <NDK の場所> linux-x86_64 28 dca mp3 truehd
```

例（リポジトリの最上位で）:

```sh
ffmpeg-ext/jni/build_ffmpeg_arm.sh "$PWD/ffmpeg-ext" "$ANDROID_HOME/ndk/27.2.12479018" linux-x86_64 28 dca mp3 truehd
```

| 引数 | 意味 |
|---|---|
| 1 | このフォルダ（`ffmpeg-ext`）の場所。絶対パスで渡す |
| 2 | NDK の場所 |
| 3 | ホストの種類（NDK の `toolchains/llvm/prebuilt/` の下のフォルダの名前） |
| 4 | Android の API レベル。アプリの minSdk と同じ 28 |
| 5 以降 | 有効にする FFmpeg のデコーダ。`dca`（DTS）、`mp3`（MPEG 音声の Layer 1〜3。Layer 2 もこのデコーダが復号する）、`truehd`（Dolby TrueHD） |

- できるもの: `jni/ffmpeg/android-libs/armeabi-v7a/` と `jni/ffmpeg/android-libs/arm64-v8a/` の `libavcodec.a`、`libavutil.a`、`libswresample.a`。
- configure の引数は、スクリプトの `COMMON_OPTIONS` と ABI ごとの指定、それに `--enable-decoder=dca --enable-decoder=mp3 --enable-decoder=truehd`。`--disable-everything` のうえで、この 3 つだけを有効にする。
- このあと、アプリのビルド（Gradle）が CMake 3.22.1 で `ffmpeg_jni.cc` と上の `.a` をリンクし、`libffmpegJNI.so` を作る。FFmpeg を先に作っておかないと、アプリのビルドは通らない。

FFmpeg を別の版や手を入れたものに差し替えるときは、`jni/ffmpeg/` の中身を替えて、同じ手順で作り直す。

## ライセンス

- **Media3 から持ってきた部分**（`java/`、`jni/ffmpeg_jni.cc`、`jni/CMakeLists.txt`、`jni/build_ffmpeg.sh`、`jni/build_ffmpeg_arm.sh`）: Apache License 2.0。著作権表示は各ファイルの見出し（The Android Open Source Project）。全文は [../LICENSE](../LICENSE)。
- **FFmpeg**: ここには入っていない。上の構成（`--enable-gpl`、`--enable-nonfree`、`--enable-version3` を使わない）でビルドしたものは、GNU LGPL 2.1 以降。全文は [../licenses/LGPL-2.1.txt](../licenses/LGPL-2.1.txt)。configure の引数を足すと、できる物のライセンスが変わることがある。
- 部品ごとの表示は [../THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md)。
