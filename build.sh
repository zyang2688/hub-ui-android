#!/bin/bash
# 编译 Go 核心和 APK。
#   ./build.sh                            调试版，不用准备签名密钥
#   ./build.sh release                    正式版，要先有签名密钥（见 README）
#   ./build.sh publish "这一版改了什么"   版本号加一、编译正式版、放到手机来取更新的地方
set -euo pipefail
cd "$(dirname "$0")"
[ -f env.sh ] && source env.sh # 可选：工具不在 PATH 里时，在这里设 JAVA_HOME、ANDROID_HOME、PATH

kind="${1:-debug}"
notes="${2:-}"
out="${HUB_UI_DIR:-$HOME/.hub-ui}/hub-app" # 电脑上的 Hub UI 从这里发给手机（/__local/hub-app/）
fail() { echo "$1" >&2; exit 1; }
case "$kind" in debug | release | publish) ;; *) fail "用法：./build.sh [debug|release|publish \"改了什么\"]" ;; esac
command -v go >/dev/null || fail "找不到 go。安装方法见 https://go.dev/doc/install"
[ -n "${ANDROID_HOME:-}" ] || fail "没有设 ANDROID_HOME（安卓 SDK 的目录）"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  ANDROID_NDK_HOME=$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1)
  [ -n "$ANDROID_NDK_HOME" ] || fail "找不到 NDK。用 sdkmanager 装一个，比如：sdkmanager 'ndk;28.2.13676358'"
fi
export ANDROID_NDK_HOME
signing="${HUB_UI_ANDROID_SIGNING:-$HOME/.hub-ui-android/signing.properties}"
if [ "$kind" != debug ] && [ ! -f "$signing" ]; then
  fail "正式版要有签名密钥：${signing}，做法见 README"
fi

if [ "$kind" = publish ]; then
  kind=release
  publish=1
  code=$(sed -n 's/^code=//p' version.properties)
  last=$([ -f "$out/latest.json" ] && python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["code"])' "$out/latest.json" || echo 0)
  if [ "$last" -ge "$code" ]; then echo "code=$((last + 1))" > version.properties; fi
fi

# gomobile 和 gobind 用 core/go.mod 里写明的版本
mkdir -p app/libs build/bin
(cd core && GOBIN="$PWD/../build/bin" go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind)
export PATH="$PWD/build/bin:$PATH"
(cd core && gomobile bind -target=android/arm64 -androidapi 29 -javapkg=io.github.zyang2688.hubui -trimpath -ldflags="-s -w" -o ../app/libs/core.aar .)
./gradlew --console=plain "assemble$(tr '[:lower:]' '[:upper:]' <<< "${kind:0:1}")${kind:1}"
ls -la app/build/outputs/apk/"$kind"/*.apk

if [ -n "${publish:-}" ]; then
  mkdir -p "$out"
  cp app/build/outputs/apk/release/app-release.apk "$out/hub.apk.new"
  NOTES="$notes" python3 - "$out" app/build/outputs/apk/release/output-metadata.json <<'PY'
import hashlib, json, os, sys
out, meta = sys.argv[1], json.load(open(sys.argv[2]))["elements"][0]
data = open(out + "/hub.apk.new", "rb").read()
info = {"code": meta["versionCode"], "version": meta["versionName"], "notes": os.environ["NOTES"], "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
json.dump(info, open(out + "/latest.json.new", "w"), ensure_ascii=False)
os.replace(out + "/hub.apk.new", out + "/hub.apk")
os.replace(out + "/latest.json.new", out + "/latest.json")
print("已发布", info["version"], info["code"], info["size"])
PY
fi
