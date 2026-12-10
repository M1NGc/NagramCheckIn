#!/usr/bin/env bash
# 不依赖 Gradle / Android Studio 的打包脚本（只需要 JDK + Android SDK build-tools）。
# 用法：./build_apk.sh
# 产物：dist/NagramCheckIn-<version>.apk（debug 签名，可直接安装）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

# 外部工具（aapt2/javac/d8/apksigner 都是 Windows 原生程序）只认 C:/ 形式路径
w() { cygpath -m "$1" 2>/dev/null || echo "$1"; }

MODULE_PROP="$ROOT/app/src/main/resources/META-INF/xposed/module.prop"
VER_NAME="$(grep '^version=' "$MODULE_PROP" | cut -d= -f2 | tr -d '\r')"
VER_CODE="$(grep '^versionCode=' "$MODULE_PROP" | cut -d= -f2 | tr -d '\r')"
APP_ID="$(grep '^id=' "$MODULE_PROP" | cut -d= -f2 | tr -d '\r')"
MIN_SDK="37"
TARGET_SDK="37"

# ── 定位 SDK ──────────────────────────────────────────────────────────────
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK" ] && [ -f "$ROOT/local.properties" ]; then
  SDK="$(grep '^sdk.dir=' "$ROOT/local.properties" | cut -d= -f2- | sed 's|\\\\|/|g' | tr -d '\r')"
fi
if [ -z "$SDK" ] && [ -d "$ROOT/../.tools/sdk" ]; then
  SDK="$ROOT/../.tools/sdk"
fi
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "找不到 Android SDK，请设置 ANDROID_SDK_ROOT 或在 local.properties 写 sdk.dir=..." >&2
  exit 1
fi

BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)"
if [ -z "$BT" ]; then
  echo "找不到 build-tools，请先 sdkmanager 安装 build-tools;${MIN_SDK}.0.0" >&2
  exit 1
fi

PLATFORM="$(ls -d "$SDK"/platforms/android-${MIN_SDK}* 2>/dev/null | sort -V | tail -1)"
if [ -z "$PLATFORM" ]; then
  echo "找不到 platforms;android-${MIN_SDK}" >&2
  exit 1
fi
ANDROID_JAR="$(w "$PLATFORM")/android.jar"

LIBXPOSED="$ROOT/libs/libxposed-api-102.jar"
if [ ! -f "$LIBXPOSED" ]; then
  echo "缺少 libs/libxposed-api-102.jar（libxposed API 102 的 classes.jar）" >&2
  exit 1
fi

echo "==> SDK        : $(w "$SDK")"
echo "==> build-tools: $(w "$BT")"
echo "==> platform   : $(w "$PLATFORM")"
echo "==> version    : $VER_NAME ($VER_CODE)"

B="$(w "$ROOT/build/tmp")"
rm -rf "$ROOT/build/tmp" "$ROOT/dist"
mkdir -p "$ROOT/build/tmp/res" "$ROOT/build/tmp/gen" "$ROOT/build/tmp/classes" \
         "$ROOT/build/tmp/dex" "$ROOT/dist"

# ── 1. 资源 ──────────────────────────────────────────────────────────────
echo "==> aapt2 compile"
"$(w "$BT")/aapt2.exe" compile --dir "$(w "$ROOT/app/src/main/res")" -o "$B/res.zip"

# AGP 从 namespace 取包名，aapt2 需要写在清单里，这里生成一份带 package 的临时清单
python - "$(w "$ROOT/app/src/main/AndroidManifest.xml")" "$B/AndroidManifest.xml" "$APP_ID" <<'PY'
import sys
src, dst, pkg = sys.argv[1], sys.argv[2], sys.argv[3]
s = open(src, encoding='utf-8').read()
s = s.replace('<manifest xmlns:android="http://schemas.android.com/apk/res/android"',
              '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="%s"' % pkg, 1)
open(dst, 'w', encoding='utf-8').write(s)
PY

echo "==> aapt2 link"
"$(w "$BT")/aapt2.exe" link \
  -o "$B/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$B/AndroidManifest.xml" \
  -R "$B/res.zip" \
  --java "$B/gen" \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$TARGET_SDK" \
  --version-code "$VER_CODE" \
  --version-name "$VER_NAME" \
  --auto-add-overlay

# ── 2. Java ──────────────────────────────────────────────────────────────
echo "==> javac"
: > "$ROOT/build/tmp/sources.txt"
find "$ROOT/app/src/main/java" "$ROOT/build/tmp/gen" -name '*.java' | while read -r f; do
  echo "$(w "$f")" >> "$ROOT/build/tmp/sources.txt"
done
javac --release 17 -encoding UTF-8 -Xlint:-options \
  -classpath "$ANDROID_JAR;$(w "$LIBXPOSED")" \
  -d "$B/classes" \
  "@$(w "$ROOT/build/tmp/sources.txt")"

# ── 3. dex ───────────────────────────────────────────────────────────────
echo "==> d8"
jar cf "$B/classes.jar" -C "$B/classes" .
"$(w "$BT")/d8.bat" --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" \
  --output "$B/dex" "$B/classes.jar"

# ── 4. 组装 APK（dex + META-INF/xposed/*）────────────────────────────────
echo "==> package"
python - "$B/base.apk" "$B/dex" "$(w "$ROOT/app/src/main/resources")" "$B/tmp.apk" <<'PY'
import os, sys, zipfile
base, dexdir, resdir, out = sys.argv[1:5]
items = []
for f in os.listdir(dexdir):
    if f.endswith('.dex'):
        items.append((os.path.join(dexdir, f), f))
for dirpath, _, files in os.walk(resdir):
    for f in files:
        full = os.path.join(dirpath, f)
        arc = os.path.relpath(full, resdir).replace('\\', '/')
        items.append((full, arc))
with zipfile.ZipFile(base) as z:
    infos = [(i, z.read(i.filename)) for i in z.infolist()
             if not (i.filename == 'classes.dex' or i.filename.startswith('META-INF/xposed'))]
with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
    for info, data in infos:
        z.writestr(info, data)
    for path, arc in items:
        z.write(path, arc)
print('  + extra entries: %d' % len(items))
PY

# ── 5. zipalign + 签名 ───────────────────────────────────────────────────
echo "==> zipalign"
"$(w "$BT")/zipalign.exe" -p -f 4 "$B/tmp.apk" "$B/aligned.apk"

KS="$ROOT/build/debug.keystore"
if [ ! -f "$KS" ]; then
  echo "==> keystore"
  keytool -genkeypair -v -keystore "$(w "$KS")" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

echo "==> apksigner"
OUT_APK="$ROOT/dist/NagramCheckIn-$VER_NAME.apk"
"$(w "$BT")/apksigner.bat" sign \
  --ks "$(w "$KS")" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$(w "$OUT_APK")" "$B/aligned.apk"
"$(w "$BT")/apksigner.bat" verify --print-certs "$(w "$OUT_APK")" | head -4

ls -la "$OUT_APK"
echo "==> done: $OUT_APK"
