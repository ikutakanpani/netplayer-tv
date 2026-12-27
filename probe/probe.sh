#!/usr/bin/env bash
# 試験アプリを adb から操作する補助。使い方:
#   ./probe.sh connect <StickのIP>   つなぐ（初回は Stick の画面で「許可」を選ぶ）。IP は ../private/device-address に覚える
#   ./probe.sh install               APK を入れる
#   ./probe.sh info                  端末の情報（デコーダ、表示モード）を取る
#   ./probe.sh play <URL> <秒> [am の追加の引数...]   再生し、ログを取り、要約と合否を出す
#        追加の引数の例: --ez tunnel true / --es async on / --ez overlay false / --ei mode 3 / --el start 60000
#   ./probe.sh seek <ミリ秒>         再生中にシークする
#   ./probe.sh shot <枚数>           画面を PNG で取る（1 秒おき）
#   ./probe.sh stop
# 結果は ../private/logs/ の下に残る（公開しない。資格情報は ../private/smb-credentials）。
set -uo pipefail
cd "$(dirname "$0")"
source ../env.sh
PKG=io.github.ikutakanpani.netplayer.probe
ACT="$PKG/.ProbeActivity"
PRIVATE=../private
DEVICE_FILE=$PRIVATE/device-address
SMB_FILE=$PRIVATE/smb-credentials
LOGS=$PRIVATE/logs
mkdir -p "$LOGS"
q() { printf "'%s'" "${1//\'/\'\\\'\'}"; }   # 端末のシェルに渡す引数を引用する
need_device() {
  [ -f "$DEVICE_FILE" ] || { echo "先に ./probe.sh connect <IP> を実行する"; exit 2; }
  export ANDROID_SERIAL="$(cat "$DEVICE_FILE"):5555"
  adb connect "$ANDROID_SERIAL" >/dev/null 2>&1
  local s; s=$(adb get-state 2>&1)
  [ "$s" = device ] || { echo "端末につながらない: $s （unauthorized なら Stick の画面で許可する。offline なら ADB デバッグと IP を確かめる）"; exit 2; }
}
stamp() { date +%Y%m%d-%H%M%S; }
case "${1:-}" in
  connect) echo "$2" > "$DEVICE_FILE"; adb connect "$2:5555"; sleep 2; adb devices -l ;;
  install) need_device; adb install -r app/build/outputs/apk/debug/app-debug.apk ;;
  info)
    need_device; out="$LOGS/info-$(stamp).log"
    adb logcat -c; adb shell am start -W -n "$ACT" >/dev/null; sleep 4
    adb logcat -d -s PROBE:I | sed -n 's/^.*PROBE *: //p' | tee "$out"
    { echo "--- getprop"; adb shell getprop | grep -E 'ro.build.version|ro.product.(model|name|cpu)|ro.hardware|ro.board'; echo "--- logcat buffer"; adb logcat -g; } >> "$out" 2>&1
    echo "== $out" ;;
  play)
    need_device; url="$2"; secs="$3"; shift 3
    extra=""; for a in "$@"; do extra+=" $(q "$a")"; done
    # SMB の資格情報は ../private/smb-credentials（1 行目がユーザー名、2 行目がパスワード）から渡す。ログには出さない
    if [[ "$url" == smb://* ]] && [ -f "$SMB_FILE" ]; then extra+=" --es user $(q "$(sed -n 1p "$SMB_FILE")") --es pass $(q "$(sed -n 2p "$SMB_FILE")")"; fi
    base="$LOGS/play-$(stamp)"; out="$base.log"; full="$base-full.log"
    adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
    adb shell dumpsys SurfaceFlinger --timestats -enable -clear >/dev/null 2>&1
    adb logcat -c
    adb logcat -v threadtime > "$full" & lp=$!          # 流しながら取る（端末のログの輪があふれても消えない）
    trap 'kill $lp 2>/dev/null' EXIT
    adb shell "am start -W -n $ACT --es url $(q "$url")$extra" >/dev/null
    end=$((SECONDS+secs)); mid=$((SECONDS+secs/2)); took=0
    while [ $SECONDS -lt $end ]; do
      sleep 2
      kill -0 $lp 2>/dev/null || { adb connect "$ANDROID_SERIAL" >/dev/null; adb logcat -v threadtime >> "$full" & lp=$!; }
      grep -qE 'PROBE *: (ended|ERROR player|ERROR prepare)' "$full" && break
      if [ $took = 0 ] && [ $SECONDS -ge $mid ]; then took=1
        layer=$(adb shell dumpsys SurfaceFlinger --list | grep -E "^SurfaceView - $PKG" | head -1 | tr -d '\r')
        { echo "layer=$layer"; adb shell "dumpsys SurfaceFlinger --latency $(q "$layer")"; } > "$base-latency.txt" 2>&1
        adb shell dumpsys SurfaceFlinger > "$base-sf.txt" 2>&1
        adb shell dumpsys media.resource_manager > "$base-rm.txt" 2>&1
        adb shell dumpsys activity activities | grep -m1 -E 'mResumedActivity|topResumedActivity' > "$base-front.txt" 2>&1
      fi
    done
    adb shell dumpsys SurfaceFlinger --timestats -dump -maxlayers 8 > "$base-timestats.txt" 2>&1
    adb shell dumpsys SurfaceFlinger --timestats -disable >/dev/null 2>&1
    sleep 1; kill $lp 2>/dev/null; trap - EXIT
    sed -n 's/^.*PROBE *: //p' "$full" > "$out"
    echo "== $out"
    grep -q '^play ' "$out" || echo "!! 先頭の行（play）がない。ログが取れていない"
    grep -E '^(play|packet|es |skip|track|tunneling|videodecoder|audiodecoder|videoformat|audioformat|audioconfig|videosize|outformat|firstframe|duration|ERROR|ended|display|release)' "$out" | sort -u -s -k1,3 | cut -c1-300
    python3 -I "$(pwd)/summarize.py" "$out" "$base-latency.txt" ;;
  dump)   # ./probe.sh dump <URL> <位置(バイト)> <長さ(バイト)> <保存先>
    need_device; url="$2"; extra=""
    if [[ "$url" == smb://* ]] && [ -f "$SMB_FILE" ]; then extra+=" --es user $(q "$(sed -n 1p "$SMB_FILE")") --es pass $(q "$(sed -n 2p "$SMB_FILE")")"; fi
    adb logcat -c; adb shell "am start -W -n $ACT --es cmd dump --es url $(q "$url") --el pos $3 --ei len $4$extra" >/dev/null
    for i in $(seq 1 60); do sleep 2; r=$(adb logcat -d -s PROBE:I | grep -o 'dump done.*'); [ -n "$r" ] && break; done; echo "$r"
    adb exec-out run-as "$PKG" cat files/dump.bin > "$5"; adb shell run-as "$PKG" rm -f files/dump.bin; ls -la "$5" ;;
  seek) need_device; adb shell am start -n "$ACT" --es cmd seek --el pos "$2" >/dev/null ;;
  shot)
    need_device; n="${2:-5}"; b="$LOGS/shot-$(stamp)"
    for i in $(seq 1 "$n"); do adb exec-out screencap -p > "$b-$i.png"; sleep 1; done; ls -la "$b"-*.png ;;
  stop)   # 表示モードを変えていた場合は、アプリが前面にいるうちに元へ戻してから終える
    need_device; adb shell am start -n "$ACT" --es cmd stop >/dev/null 2>&1; sleep 4; adb shell am force-stop "$PKG" ;;
  *) sed -n '2,11p' "$0" ;;
esac
