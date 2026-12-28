#!/usr/bin/env bash
# GitHub の Release を作り、dist/<タグ>/ の配布物を添付する（配る人の作業用）。
# 使い方:
#   scripts/make-release.sh v0.2.5               Release を作る
#   scripts/make-release.sh v0.2.5 --dry-run     何をするかを出すだけ。GitHub へは何も送らない
#   scripts/make-release.sh v0.2.5 --ask-token   トークンを、その場で聞く（git の資格情報を使わない）
# 前提:
#   - dist/<タグ>/ に、netplayer-<版>.apk、ffmpeg-*-source.tar.gz、jcifs-*-sources.jar、SHA256SUMS.txt、
#     RELEASE-NOTES.md がある（dist/ はリポジトリに入れていない。配る人の手元で作る）
#   - 手元の main が push 済み（Release のタグは、いまの HEAD のコミットに付ける）
# トークン: このリポジトリの Contents に「Read and write」が要る（個人用アクセストークンなど）。次の順で探す。
#   1. 環境変数 GITHUB_TOKEN
#   2. git が push に使う資格情報（git credential fill）。VS Code の中の端末では、VS Code が GitHub に
#      サインインしていれば、それが使われる（git push でトークンを聞かれないのと同じ仕組み）。
#      git に資格情報の入手先（GIT_ASKPASS か credential.helper）が設定されているときだけ試す
#   3. その場で、画面に出さずに聞く
#   どれも、このスクリプトは保存しない。画面にも出さない。
# 要るもの: git、curl、python3、sha256sum。
set -euo pipefail
unset CDPATH

die() { echo "make-release: $*" >&2; exit 1; }

TAG="${1:-}"
DRY=0
ASK=0
for a in "${@:2}"; do
  case "$a" in
    --dry-run) DRY=1 ;;
    --ask-token) ASK=1 ;;
    *) die "分からない引数: $a" ;;
  esac
done
[[ "$TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "タグを v0.2.5 の形で渡す"
VERSION="${TAG#v}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST="$ROOT/dist/$TAG"
cd "$ROOT"

# --- 手元の点検
[ -d "$DIST" ] || die "dist/$TAG がない"
NOTES="$DIST/RELEASE-NOTES.md"
[ -f "$NOTES" ] || die "dist/$TAG/RELEASE-NOTES.md がない"
[ -f "$DIST/SHA256SUMS.txt" ] || die "dist/$TAG/SHA256SUMS.txt がない"
[ -f "$DIST/netplayer-$VERSION.apk" ] || die "dist/$TAG/netplayer-$VERSION.apk がない"
( cd "$DIST" && sha256sum --quiet -c SHA256SUMS.txt ) || die "配布物が SHA256SUMS.txt と合わない"
# 添付するもの: SHA256SUMS.txt に書いてあるファイルと、SHA256SUMS.txt
mapfile -t ASSETS < <(awk '{print $2}' "$DIST/SHA256SUMS.txt")
ASSETS+=("SHA256SUMS.txt")

[ -z "$(git status --porcelain)" ] || die "コミットしていない変更がある"
grep -q "versionName = \"$VERSION\"" netplayer/app/build.gradle.kts \
  || die "アプリの版（build.gradle.kts の versionName）が $VERSION でない"
HEAD_SHA="$(git rev-parse HEAD)"

URL="$(git remote get-url origin)"
[[ "$URL" =~ github\.com[:/]([^/]+)/([^/.]+)(\.git)?$ ]] || die "origin が GitHub の URL でない: $URL"
OWNER="${BASH_REMATCH[1]}"; REPO="${BASH_REMATCH[2]}"
API="https://api.github.com/repos/$OWNER/$REPO"
UPLOADS="https://uploads.github.com/repos/$OWNER/$REPO"

# push 済みかどうか（公開の読み取りなので、トークンは要らない）
REMOTE_SHA="$(git ls-remote origin refs/heads/main | awk '{print $1}')"
[ "$REMOTE_SHA" = "$HEAD_SHA" ] || die "手元の HEAD（${HEAD_SHA:0:7}）が、GitHub の main（${REMOTE_SHA:0:7}）と違う。先に git push する"
[ -z "$(git ls-remote origin "refs/tags/$TAG")" ] || die "タグ $TAG は、GitHub にもうある"

echo "リポジトリ: $OWNER/$REPO"
echo "タグ: $TAG → コミット ${HEAD_SHA:0:7}"
echo "題: NetPlayer $VERSION"
echo "説明: dist/$TAG/RELEASE-NOTES.md（$(wc -l < "$NOTES") 行）"
for f in "${ASSETS[@]}"; do printf '添付: %s（%s バイト）\n' "$f" "$(stat -c %s "$DIST/$f")"; done
if [ "$DRY" = 1 ]; then echo "（--dry-run。GitHub へは何も送っていない）"; exit 0; fi

# --- トークン（引数や画面に出さない。curl へは、権限を絞った一時ファイルで渡す）
TOKEN="${GITHUB_TOKEN:-}"
SOURCE="環境変数 GITHUB_TOKEN"
if [ -z "$TOKEN" ] && [ "$ASK" = 0 ] \
    && { [ -n "${GIT_ASKPASS:-}" ] || [ -n "$(git config --get-all credential.helper || true)" ]; }; then
  # git が push に使うのと同じ資格情報をもらう（端末では聞かせない。入手先が答えなければ、次へ進む）
  TOKEN="$(printf 'protocol=https\nhost=github.com\npath=%s/%s.git\n\n' "$OWNER" "$REPO" \
    | GIT_TERMINAL_PROMPT=0 git credential fill 2>/dev/null | sed -n 's/^password=//p' || true)"
  SOURCE="git の資格情報"
fi
if [ -z "$TOKEN" ]; then
  read -rsp "GitHub のトークン: " TOKEN || true; echo
  SOURCE="入力"
fi
echo "トークン: $SOURCE を使う"
[ -n "$TOKEN" ] || die "トークンが空"
TMP="$(mktemp -d "${XDG_RUNTIME_DIR:-/tmp}/make-release.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
chmod 700 "$TMP"
( umask 077; printf 'Authorization: Bearer %s\nAccept: application/vnd.github+json\nX-GitHub-Api-Version: 2022-11-28\n' "$TOKEN" > "$TMP/headers" )
unset TOKEN

# 応答の本文を $TMP/body に置き、HTTP の状態を返す
api() { curl -sS -o "$TMP/body" -w '%{http_code}' -H @"$TMP/headers" "$@"; }
field() { python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get(sys.argv[2],""))' "$TMP/body" "$1"; }
fail() { echo "GitHub の応答:" >&2; head -c 600 "$TMP/body" >&2; echo >&2; die "$1"; }

# --- 下書きで作る（添付が終わるまで、公開しない）
python3 - "$TAG" "$HEAD_SHA" "$VERSION" "$NOTES" > "$TMP/create.json" <<'P'
import json, sys
tag, sha, version, notes = sys.argv[1:5]
print(json.dumps({"tag_name": tag, "target_commitish": sha, "name": "NetPlayer " + version,
                  "body": open(notes, encoding="utf-8").read(), "draft": True, "prerelease": False}))
P
code="$(api -X POST "$API/releases" -H 'Content-Type: application/json' --data-binary @"$TMP/create.json")"
[ "$code" = 201 ] || fail "Release を作れなかった（HTTP $code）。トークンの権限（Contents: Read and write）を確かめる。別のトークンを使うなら --ask-token を付ける"
ID="$(field id)"
echo "下書きを作った（id $ID）"

# --- 添付
for f in "${ASSETS[@]}"; do
  code="$(api -X POST "$UPLOADS/releases/$ID/assets?name=$f" -H 'Content-Type: application/octet-stream' --data-binary @"$DIST/$f")"
  [ "$code" = 201 ] || fail "$f を添付できなかった（HTTP $code）。下書き（id $ID）は残っている。GitHub の画面で消してから、やり直す"
  [ "$(field size)" = "$(stat -c %s "$DIST/$f")" ] || fail "$f の大きさが合わない。下書き（id $ID）は残っている"
  echo "添付した: $f"
done

# --- 公開する
code="$(api -X PATCH "$API/releases/$ID" -H 'Content-Type: application/json' --data-binary '{"draft": false}')"
[ "$code" = 200 ] || fail "公開できなかった（HTTP $code）。下書き（id $ID）は残っている。GitHub の画面で公開できる"
echo "公開した: $(field html_url)"
