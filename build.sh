#!/bin/bash
# Prism for Android — manual SDK build (no Gradle daemon).
# Works locally and on GitHub Actions ubuntu.
# Env overrides: JAVA_HOME, ANDROID_HOME / ANDROID_SDK_ROOT, KEYSTORE,
# OUT_APK, TOOL_CACHE (bundled yt-dlp/ffmpeg artifact cache).
set -euo pipefail
cd "$(dirname "$0")"

# --- locate JDK 17 ---
if [ -z "${JAVA_HOME:-}" ]; then
  if [ -d "$HOME/workspace/android-build/jdk-17.0.21+9" ]; then
    JAVA_HOME="$HOME/workspace/android-build/jdk-17.0.21+9"
  elif command -v java >/dev/null 2>&1; then
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
  fi
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

# --- locate Android SDK ---
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android-sdk}}"
export ANDROID_HOME
BUILD_TOOLS="$(ls -d "$ANDROID_HOME"/build-tools/* 2>/dev/null | sort -V | tail -1)"
PLATFORM="$(ls -d "$ANDROID_HOME"/platforms/android-* 2>/dev/null | sort -V | tail -1)"
if [ -z "$BUILD_TOOLS" ] || [ -z "$PLATFORM" ]; then
  echo "Android SDK build-tools/platform not found under $ANDROID_HOME" >&2
  exit 1
fi
export PATH="$BUILD_TOOLS:$PATH"
ANDROID_JAR="$PLATFORM/android.jar"

# --- Phase 4 bundled tools (yt-dlp + ffmpeg, arm64) ---
# Android W^X: executables must ship as native libs in the APK and run
# from nativeLibraryDir; downloading them into app data and exec-ing
# fails on modern Android. We package the youtubedl-android 0.18.1
# Maven Central AAR payloads (GPL-3.0 wrapper; ffmpeg build with x264,
# Python 3.12, yt-dlp 2025.11.12, QuickJS), arm64-v8a only, SHA-256
# pinned and verified on every build. See THIRD_PARTY.md.
TOOL_VERSION="0.18.1"
MAVEN="https://repo1.maven.org/maven2/io/github/junkfood02/youtubedl-android"
LIBRARY_SHA256="579b5fb480892b1abc2b218c2089699d52759cc8d7ba256bf876453f0365faef"
FFMPEG_SHA256="0a87ffa6cf912b0fe76c1a99b9107f543ee2f247935fae2c71f0822eb7bc5f49"
if [ -z "${TOOL_CACHE:-}" ]; then
  if [ -d "$HOME/workspace/prism-android/tool-cache" ]; then
    TOOL_CACHE="$HOME/workspace/prism-android/tool-cache"
  else
    TOOL_CACHE="$PWD/build/tool-cache"
  fi
fi
mkdir -p "$TOOL_CACHE"
fetch_tool() { # name sha256
  local file="$TOOL_CACHE/$1-$TOOL_VERSION.aar"
  if [ ! -f "$file" ]; then
    echo "== download $1 $TOOL_VERSION (Maven Central) =="
    curl -fL --retry 3 -o "$file.tmp" \
      "$MAVEN/$1/$TOOL_VERSION/$1-$TOOL_VERSION.aar"
    mv "$file.tmp" "$file"
  fi
  echo "$2  $file" | sha256sum -c - >/dev/null \
    || { echo "SHA-256 mismatch for $file" >&2; exit 1; }
  echo "verified $1-$TOOL_VERSION.aar sha256=$2"
}
if [ "${PRISM_TEST_X86:-}" != "1" ]; then
  fetch_tool library "$LIBRARY_SHA256"
  fetch_tool ffmpeg "$FFMPEG_SHA256"
fi

SRC="app/src/main"
# Adaptive-icon foreground is stored as base64 text (assets/icon/) so the
# repository stays text-only; materialize the PNG before aapt2 runs.
mkdir -p "$SRC/res/mipmap-xxxhdpi"
base64 -d assets/icon/ic_launcher_foreground.png.b64 \
  > "$SRC/res/mipmap-xxxhdpi/ic_launcher_foreground.png"
OUT="build"
OUT_APK="${OUT_APK:-$OUT/prism-android-v1.2.1.apk}"
# Keep the tool cache when it lives under build/.
if [ "$TOOL_CACHE" = "$PWD/build/tool-cache" ]; then
  find "$OUT" -mindepth 1 -maxdepth 1 ! -name tool-cache \
    -exec rm -rf {} + 2>/dev/null || true
else
  rm -rf "$OUT"
fi
mkdir -p "$OUT/gen" "$OUT/obj" "$OUT/dex" "$OUT/native/lib/arm64-v8a" \
  "$OUT/assets"

echo "== stage native tools (arm64-v8a) =="
if [ "${PRISM_TEST_X86:-}" = "1" ]; then
  echo "PRISM_TEST_X86=1: skipping arm64 native tools (emulator test variant only; shipped APK stays arm64)"
  cp -r "$SRC/assets/." "$OUT/assets/"
else
python3 - "$TOOL_CACHE" "$OUT" <<'PYEOF'
import hashlib, pathlib, sys, zipfile
cache, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
expected = {
    "libpython.so": "58ba29cfc5a6d88281c07b2b480fb1d8cce1b78f280b002347f792cfd9cf5901",
    "libpython.zip.so": "7edecb6c9bd3a94456168d44911d8aea9f917bedef90c320a29500d92ac3eb62",
    "libqjs.so": "a0fe160a8cd76eec34132f945664856e96687d701e3b1ff28dff44ea1fad13bc",
    "libffmpeg.so": "1b8d5c371ea79e6e7a1930b31f2ad6a2731e48d75ceddc9c36dffda6e0092401",
    "libffmpeg.zip.so": "4664a895283f9f31786be39b0c484c1f96631f02c7c7f9c70a4a4a2da324a092",
    "libffprobe.so": "a4d4a6d1562aa87934e99ee1a43f8090ec1040659cedb667d6edf3aa08408c5e",
}
def check(name, data):
    digest = hashlib.sha256(data).hexdigest()
    if digest != expected[name]:
        sys.exit(f"SHA-256 mismatch for {name}: {digest}")
    print(f"verified {name} {len(data)} bytes sha256={digest}")
    # Executables must be AArch64 ELF (machine 183); payload zips are zips.
    if name.endswith(".zip.so"):
        if data[:2] != b"PK":
            sys.exit(f"{name} is not a zip payload")
    else:
        if data[:4] != b"\x7fELF" or data[18] + (data[19] << 8) != 183:
            sys.exit(f"{name} is not an AArch64 ELF")
for aar in ("library-0.18.1.aar", "ffmpeg-0.18.1.aar"):
    with zipfile.ZipFile(cache / aar) as z:
        for info in z.infolist():
            if info.filename.startswith("jni/arm64-v8a/") and not info.is_dir():
                name = pathlib.Path(info.filename).name
                data = z.read(info.filename)
                check(name, data)
                (out / "native/lib/arm64-v8a" / name).write_bytes(data)
            if info.filename == "res/raw/ytdlp":
                data = z.read(info.filename)
                digest = hashlib.sha256(data).hexdigest()
                want = "89a0d9058ea9018e380b7771898ff46e393a1986dcd13fef331693c87ce1fca4"
                if digest != want:
                    sys.exit(f"SHA-256 mismatch for ytdlp: {digest}")
                print(f"verified ytdlp {len(data)} bytes sha256={digest}")
                (out / "assets/ytdlp").write_bytes(data)
PYEOF
cp -r "$SRC/assets/." "$OUT/assets/"
fi

echo "== aapt2 compile =="
aapt2 compile --dir "$SRC/res" -o "$OUT/compiled.zip"

echo "== aapt2 link =="
MANIFEST="$SRC/AndroidManifest.xml"
MIN_SDK=29
if [ -n "${PRISM_TEST_MIN_SDK:-}" ]; then
  # Emulator-only variant (e.g. API 28 ARM image that boots under TCG);
  # shipped APK always keeps minSdk 29.
  MIN_SDK="$PRISM_TEST_MIN_SDK"
  MANIFEST="$OUT/AndroidManifest.xml"
  sed "s/android:minSdkVersion=\"29\"/android:minSdkVersion=\"$MIN_SDK\"/" \
    "$SRC/AndroidManifest.xml" > "$MANIFEST"
fi
aapt2 link -I "$ANDROID_JAR" --manifest "$MANIFEST" \
  -A "$OUT/assets" \
  -o "$OUT/unsigned.apk" "$OUT/compiled.zip" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version 34 \
  --auto-add-overlay --java "$OUT/gen"

echo "== javac =="
find "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
find "$SRC/java" -name "*.java" >> "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -nowarn -cp "$ANDROID_JAR" \
  -d "$OUT/obj" @"$OUT/sources.txt"

echo "== d8 =="
# shellcheck disable=SC2046
d8 --release --lib "$ANDROID_JAR" --output "$OUT/dex" $(find "$OUT/obj" -name "*.class")

echo "== package, align, sign =="
cp "$OUT/unsigned.apk" "$OUT/app.apk"
(cd "$OUT/dex" && zip -q ../app.apk classes.dex)
# Native libs stored uncompressed so the installer extracts them to
# nativeLibraryDir for exec (extractNativeLibs=true); zipalign -p
# page-aligns the .so entries.
(cd "$OUT/native" && zip -q -0 -r ../app.apk lib)
KEYSTORE="${KEYSTORE:-$HOME/workspace/android-build/debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
  KEYSTORE="$OUT/debug.keystore"
  keytool -genkey -v -keystore "$KEYSTORE" \
    -storepass android -alias androiddebugkey -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000 \
    > "$OUT/keytool.log" 2>&1
fi
zipalign -p -f 4 "$OUT/app.apk" "$OUT/app-aligned.apk"
zipalign -c -p 4 "$OUT/app-aligned.apk"
apksigner sign --ks "$KEYSTORE" \
  --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey \
  --out "$OUT_APK" "$OUT/app-aligned.apk"
apksigner verify "$OUT_APK"
aapt2 dump badging "$OUT_APK" > "$OUT/badging.txt" && head -5 "$OUT/badging.txt"
unzip -l "$OUT_APK" | grep -E "lib/arm64|assets/ytdlp|classes.dex" || true
ls -lh "$OUT_APK"
sha256sum "$OUT_APK"
echo "BUILD_OK $OUT_APK"
