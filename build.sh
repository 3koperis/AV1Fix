#!/usr/bin/env bash
# Builds the AV1Fix APK straight from the command line (no Gradle, no Android Studio).
#
# Requirements:
#   - JDK 17+  (javac, keytool)
#   - Android SDK with a platform (android-34/35) and build-tools (34/35)
#     -> set ANDROID_HOME (or ANDROID_SDK_ROOT) to the SDK directory
#   - python3 (only used to add classes.dex into the APK zip)
#
# Usage:  bash build.sh [versionCode] [versionName]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
VER="${1:-1}"
VERNAME="${2:-1.0}"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
[ -d "$SDK" ] || { echo "Android SDK not found. Set ANDROID_HOME."; exit 1; }

pick() { # newest matching directory
  ls -d "$@" 2>/dev/null | sort -V | tail -1
}
BT=$(pick "$SDK"/build-tools/*)
PLATFORM="$(pick "$SDK"/platforms/android-*)/android.jar"
[ -f "$PLATFORM" ] || { echo "No Android platform installed in $SDK/platforms"; exit 1; }

# Native tools need native paths on Windows (C:/...), bash wants POSIX paths.
if command -v cygpath >/dev/null 2>&1; then
  WROOT=$(cygpath -m "$ROOT"); WBT=$(cygpath -m "$BT"); WPLAT=$(cygpath -m "$PLATFORM")
  # Windows .bat tools (d8/apksigner) need a native JAVA_HOME
  [ -n "${JAVA_HOME:-}" ] && export JAVA_HOME="$(cygpath -m "$JAVA_HOME")"
else
  WROOT=$ROOT; WBT=$BT; WPLAT=$PLATFORM
fi
exe() { # adds .bat on Windows builds
  if [ -f "$1.bat" ]; then echo "$1.bat"; else echo "$1"; fi
}
AAPT2=$(exe "$BT/aapt2"); ZIPALIGN=$(exe "$BT/zipalign"); APKSIGNER=$(exe "$BT/apksigner"); D8=$(exe "$BT/d8")
KEYTOOL="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"
command -v "$KEYTOOL" >/dev/null 2>&1 || KEYTOOL=keytool
command -v "$KEYTOOL" >/dev/null 2>&1 || { echo "keytool not found (set JAVA_HOME to a JDK)"; exit 1; }

B=$WROOT/build
cd "$ROOT"
rm -rf build; mkdir -p "$WROOT/build/gen" "$WROOT/build/classes" "$WROOT/build/dex"

echo "== aapt2"
"$AAPT2" compile --dir "$WROOT/app/res" -o "$B/res.zip"
sed -e 's/android:versionCode="[0-9]*"/android:versionCode="'"$VER"'"/' \
    -e 's/android:versionName="[^"]*"/android:versionName="'"$VERNAME"'"/' \
    "$WROOT/app/AndroidManifest.xml" > "$WROOT/build/AndroidManifest.xml"
"$AAPT2" link -o "$B/base.apk" -I "$WPLAT" --manifest "$B/AndroidManifest.xml" -R "$B/res.zip" \
  --java "$B/gen" --min-sdk-version 29 --target-sdk-version 34 --auto-add-overlay

echo "== javac"
find "$B/gen" "$WROOT/app/java" -name "*.java" > "$ROOT/build/sources.txt"
javac -nowarn -source 8 -target 8 -bootclasspath "$WPLAT" -cp "$WPLAT" -d "$WROOT/build/classes" @"$B/sources.txt"

echo "== d8"
find "$B/classes" -name "*.class" > "$ROOT/build/classes.txt"
"$D8" --release --lib "$WPLAT" --min-api 29 --output "$WROOT/build/dex" @"$B/classes.txt" > "$ROOT/build/d8.log" 2>&1 || { cat "$ROOT/build/d8.log"; exit 1; }

echo "== package + sign"
PY=$(command -v python3 || command -v python || true)
[ -n "$PY" ] || { echo "python3 required to package classes.dex"; exit 1; }
"$PY" - "$B/unsigned.apk" "$B/base.apk" "$B/dex/classes.dex" <<'PY'
import sys, zipfile
out, base, dex = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, 'w') as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        zi = zipfile.ZipInfo(item.filename, date_time=item.date_time)
        zi.compress_type = item.compress_type
        zout.writestr(zi, data)
    zout.write(dex, 'classes.dex')
PY
"$ZIPALIGN" -f 4 "$B/unsigned.apk" "$B/aligned.apk"

KS=$WROOT/keystore.jks
if [ ! -f "$ROOT/keystore.jks" ]; then
  echo "== generating keystore.jks (keep it to ship updates people can install over)"
  "$KEYTOOL" -genkeypair -keystore "$KS" -storepass android -keypass android -alias av1fix \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=AV1Fix" >/dev/null 2>&1
fi
mkdir -p "$ROOT/dist"
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$WROOT/dist/AV1Fix-$VERNAME.apk" "$B/aligned.apk"
ls -la "$ROOT/dist/AV1Fix-$VERNAME.apk"
echo "BUILD OK -> dist/AV1Fix-$VERNAME.apk"
