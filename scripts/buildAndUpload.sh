#!/usr/bin/env bash
set -euo pipefail

# Change directory to the root of the project
SCRIPT_PATH="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"

# Re-exec inside `nix develop` on NixOS unless we are already inside the Android dev shell
# (which provides JDK 21 with jlink, Nix-patched aapt2, and working adb).
in_nix_dev_shell() {
    [ -n "${JAVA_HOME:-}" ] &&
        [ -x "$JAVA_HOME/bin/jlink" ] &&
        [ -n "${ANDROID_NDK_ROOT:-}" ] &&
        [ -d "${ANDROID_NDK_ROOT}/toolchains/llvm/prebuilt" ] &&
        [[ "${GRADLE_OPTS:-}" == *"android.aapt2FromMavenOverride="* ]]
}

if ! in_nix_dev_shell && command -v nix >/dev/null 2>&1; then
    exec nix develop path:./nix --command "$SCRIPT_PATH" "$@"
fi

# Locate adb executable
if command -v adb >/dev/null 2>&1; then
    ADB="adb"
elif [ -n "${ANDROID_HOME:-}" ] && [ -f "$ANDROID_HOME/platform-tools/adb" ]; then
    ADB="$ANDROID_HOME/platform-tools/adb"
elif [ -f "$HOME/Android/Sdk/platform-tools/adb" ]; then
    ADB="$HOME/Android/Sdk/platform-tools/adb"
elif [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -f "$ANDROID_SDK_ROOT/platform-tools/adb" ]; then
    ADB="$ANDROID_SDK_ROOT/platform-tools/adb"
else
    echo "❌ Could not find adb executable." >&2
    exit 1
fi

FFMPEG_CHECK="$PROJECT_ROOT/app/src/main/cpp/third_party/ffmpeg/arm64-v8a/lib"
if [ ! -f "$FFMPEG_CHECK/libavformat.a" ] || [ ! -f "$FFMPEG_CHECK/libswresample.a" ]; then
    echo "==> Prebuilt FFmpeg libraries not found; building audio-only FFmpeg..."
    "$PROJECT_ROOT/scripts/buildFfmpegAndroid.sh"
fi

echo "==> Building debug APK..."
GRADLE_ARGS=(assembleDebug --no-daemon --no-configuration-cache)
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jlink" ]; then
    GRADLE_ARGS+=(-Dorg.gradle.java.home="$JAVA_HOME" -Porg.gradle.java.installations.auto-detect=false)
fi
./gradlew "${GRADLE_ARGS[@]}" "$@"

APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
if [ ! -f "$APK_PATH" ]; then
    echo "❌ Expected APK not found at $APK_PATH" >&2
    exit 1
fi

echo "==> Checking for connected Android device..."
DEVICE_ID="$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
if [ -z "$DEVICE_ID" ]; then
    echo "⚠️  No connected device detected via adb. APK built at: $APK_PATH"
    exit 1
fi

echo "==> Installing APK to device $DEVICE_ID..."
"$ADB" -s "$DEVICE_ID" install -r "$APK_PATH"

echo "==> Launching app on device..."
PACKAGE_NAME="com.pidog.lufstracer"
MAIN_ACTIVITY=".MainActivity"
"$ADB" -s "$DEVICE_ID" shell am start -n "$PACKAGE_NAME/$MAIN_ACTIVITY"
echo "==> App successfully built, installed, and launched!"
