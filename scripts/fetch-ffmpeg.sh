#!/usr/bin/env bash
# FFmpeg のソースを、決まったコミットで ffmpeg-ext/jni/ffmpeg/ に取得する。--build を付けると、続けてビルドする。
# 使い方:
#   scripts/fetch-ffmpeg.sh            取得だけ。すでにあれば、コミットが合っているかを確かめるだけ（取り直さない）
#   scripts/fetch-ffmpeg.sh --build    取得のあと、ffmpeg-ext/jni/build_ffmpeg_arm.sh で ARM の 2 種類の静的なライブラリを作る
# 要るもの: git。--build には、Android NDK 27.2.12479018、make と、Linux か macOS。
# NDK の場所は、ANDROID_NDK_HOME があればそれ、なければ $ANDROID_HOME/ndk/27.2.12479018。
# FFmpeg の版と、ビルドの引数の意味は ffmpeg-ext/README.md。
set -euo pipefail
unset CDPATH

FFMPEG_URL=https://github.com/FFmpeg/FFmpeg.git
# 枝 release/6.0 のコミット（ソースの RELEASE ファイルの値は 6.0.2）。枝は先へ進むので、コミットで固定する
FFMPEG_COMMIT=573f2b81ebd97da81def2ba762e81b0328547004
NDK_VERSION=27.2.12479018
ANDROID_API=28      # アプリの minSdk と同じ
DECODERS=(dca mp3 truehd)      # 有効にする FFmpeg のデコーダ（DTS、MPEG 音声の Layer 1〜3、Dolby TrueHD）

die() { echo "fetch-ffmpeg: $*" >&2; exit 1; }
warn() { echo "fetch-ffmpeg: 注意: $*" >&2; }
usage() { sed -n '2,8p' "$0" | sed 's/^# \{0,1\}//'; }

BUILD=0
for a in "$@"; do
  case "$a" in
    --build) BUILD=1 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
  esac
done

# 場所は、このスクリプトの置き場から決める（どこから呼んでも同じ）
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
EXT="$ROOT/ffmpeg-ext"
DEST="$EXT/jni/ffmpeg"
BUILD_SCRIPT="$EXT/jni/build_ffmpeg_arm.sh"
[ -f "$BUILD_SCRIPT" ] || die "ffmpeg-ext/jni/build_ffmpeg_arm.sh がない。リポジトリの中の scripts/ から実行する"

# いまある木のコミット（まだ何も取り出していなければ空）。
# 上の階層のリポジトリを見に行かないよう、.git の場所を名指しする
current_commit() { git --git-dir="$DEST/.git" rev-parse --verify -q 'HEAD^{commit}' 2>/dev/null || true; }

fetch() {
  command -v git >/dev/null 2>&1 || die "git がない"
  echo "FFmpeg を取得する: $FFMPEG_URL （コミット $FFMPEG_COMMIT）"
  mkdir -p "$DEST"
  git init -q "$DEST"
  if git -C "$DEST" remote get-url origin >/dev/null 2>&1; then
    git -C "$DEST" remote set-url origin "$FFMPEG_URL"
  else
    git -C "$DEST" remote add origin "$FFMPEG_URL"
  fi
  # 浅い取得（このコミットだけ）
  git -C "$DEST" fetch --depth 1 origin "$FFMPEG_COMMIT"
  git -C "$DEST" -c advice.detachedHead=false checkout -q FETCH_HEAD
  [ "$(current_commit)" = "$FFMPEG_COMMIT" ] || die "取得したコミットが合わない: $(current_commit)"
  echo "取得した: ffmpeg-ext/jni/ffmpeg （$FFMPEG_COMMIT）"
}

if [ -e "$DEST/.git" ]; then
  have="$(current_commit)"
  if [ -z "$have" ]; then
    # 前の取得が途中で止まった形。続きから取る
    fetch
  elif [ "$have" = "$FFMPEG_COMMIT" ]; then
    echo "FFmpeg はすでにある。コミットは合っている（$FFMPEG_COMMIT）"
    if ! git -C "$DEST" diff --quiet HEAD -- 2>/dev/null; then
      warn "FFmpeg のソースに、コミットからの変更がある（git -C ffmpeg-ext/jni/ffmpeg status で確かめる）"
    fi
  else
    die "ffmpeg-ext/jni/ffmpeg のコミットが違う: $have （決まったコミットは $FFMPEG_COMMIT）。フォルダを消すか移してから、やり直す"
  fi
elif [ -d "$DEST" ] && [ -n "$(ls -A "$DEST")" ]; then
  # git を使わずに置いた木（tar を展開したなど）。コミットは確かめられない
  [ -f "$DEST/configure" ] || die "ffmpeg-ext/jni/ffmpeg に FFmpeg のソースでないものがある。フォルダを消すか移してから、やり直す"
  warn "ffmpeg-ext/jni/ffmpeg は git の管理の下にないので、コミットを確かめられない（RELEASE の値: $(head -n 1 "$DEST/RELEASE" 2>/dev/null || echo 不明)）"
else
  fetch
fi

[ "$BUILD" = 1 ] || { echo "ビルドするときは --build を付ける"; exit 0; }

# ===== ビルド =====
NDK="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK" ]; then
  [ -n "${ANDROID_HOME:-}" ] || die "ANDROID_NDK_HOME か ANDROID_HOME を設定する（NDK $NDK_VERSION の場所を決めるため）"
  NDK="$ANDROID_HOME/ndk/$NDK_VERSION"
fi
[ -d "$NDK" ] || die "NDK がない: $NDK （NDK $NDK_VERSION を入れるか、ANDROID_NDK_HOME で場所を示す）"

case "$(uname -s)" in
  Linux) HOST=linux-x86_64 ;;
  Darwin) HOST=darwin-x86_64 ;;
  *) die "このホストではビルドできない: $(uname -s) （Linux か macOS で実行する）" ;;
esac
[ -d "$NDK/toolchains/llvm/prebuilt/$HOST" ] || die "NDK にこのホスト用の道具がない: toolchains/llvm/prebuilt/$HOST"
command -v make >/dev/null 2>&1 || die "make がない"

ndk_rev="$(sed -n 's/^Pkg\.Revision *= *//p' "$NDK/source.properties" 2>/dev/null || true)"
[ "$ndk_rev" = "$NDK_VERSION" ] || warn "NDK の版が $NDK_VERSION でない（${ndk_rev:-不明}）。アプリのビルドは $NDK_VERSION を使う"

echo "FFmpeg をビルドする（ホスト $HOST、API $ANDROID_API、デコーダ ${DECODERS[*]}）"
bash "$BUILD_SCRIPT" "$EXT" "$NDK" "$HOST" "$ANDROID_API" "${DECODERS[@]}"

for abi in armeabi-v7a arm64-v8a; do
  [ -f "$DEST/android-libs/$abi/libavcodec.a" ] || die "ビルドは終わったが、ライブラリがない: ffmpeg-ext/jni/ffmpeg/android-libs/$abi/libavcodec.a"
done
echo "できた: ffmpeg-ext/jni/ffmpeg/android-libs/ （armeabi-v7a、arm64-v8a）。続けてアプリをビルドできる"
