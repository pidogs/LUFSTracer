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

# Configuration
ADB_HOST="${ADB_HOST:-100.83.103.47}"
PORT_CACHE_DIR="${XDG_CACHE_HOME:-$HOME/.cache}/lufstracer"
PORT_CACHE_FILE="$PORT_CACHE_DIR/adb-network-port"
PACKAGE_NAME="com.pidog.lufstracer"
MAIN_ACTIVITY=".MainActivity"

# Parse optional port/host arguments; forward everything else to Gradle
CLI_PORT="${ADB_PORT:-}"
GRADLE_EXTRA_ARGS=()
while [ $# -gt 0 ]; do
    case "$1" in
        -p|--port)
            if [ $# -lt 2 ]; then
                echo "❌ Missing value for $1" >&2
                exit 1
            fi
            CLI_PORT="$2"
            shift 2
            ;;
        --port=*)
            CLI_PORT="${1#*=}"
            shift
            ;;
        --host)
            if [ $# -lt 2 ]; then
                echo "❌ Missing value for $1" >&2
                exit 1
            fi
            ADB_HOST="$2"
            shift 2
            ;;
        --host=*)
            ADB_HOST="${1#*=}"
            shift
            ;;
        *)
            if [ -z "$CLI_PORT" ] && [[ "$1" =~ ^[0-9]+$ ]]; then
                CLI_PORT="$1"
            else
                GRADLE_EXTRA_ARGS+=("$1")
            fi
            shift
            ;;
    esac
done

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

"$ADB" start-server >/dev/null 2>&1 || true

save_port() {
    mkdir -p "$PORT_CACHE_DIR"
    printf '%s\n' "$1" > "$PORT_CACHE_FILE"
}

get_device_state() {
    local target="$1"
    "$ADB" devices | awk -v t="$target" 'NR>1 && $1==t {print $2; exit}'
}

try_connect() {
    local port="$1"
    local target="$ADB_HOST:$port"
    local out=""
    local state=""

    echo "==> Trying adb connect $target..."
    if command -v timeout >/dev/null 2>&1; then
        out="$(timeout 8 "$ADB" connect "$target" 2>&1 || true)"
    else
        out="$("$ADB" connect "$target" 2>&1 || true)"
    fi
    [ -n "$out" ] && echo "    $out"

    state="$(get_device_state "$target")"
    if [ "$state" = "device" ]; then
        return 0
    fi

    if [ "$state" = "unauthorized" ]; then
        echo "⚠️  Device $target is unauthorized. Accept the debugging prompt on your phone (or enter 'p' to pair)."
    fi

    "$ADB" disconnect "$target" >/dev/null 2>&1 || true
    return 1
}

CONNECTED_PORT=""

# 1. If a port was explicitly provided on the CLI/env, try it first
if [ -n "$CLI_PORT" ]; then
    if try_connect "$CLI_PORT"; then
        CONNECTED_PORT="$CLI_PORT"
    else
        echo "⚠️  Could not connect to $ADB_HOST:$CLI_PORT."
    fi
fi

# 2. Check if this host is already connected in `adb devices`
if [ -z "$CONNECTED_PORT" ]; then
    EXISTING_TARGET="$("$ADB" devices | awk -v h="$ADB_HOST:" 'NR>1 && index($1, h)==1 && $2=="device" {print $1; exit}')"
    if [ -n "$EXISTING_TARGET" ]; then
        CONNECTED_PORT="${EXISTING_TARGET#"$ADB_HOST:"}"
        echo "==> Already connected to $EXISTING_TARGET"
    fi
fi

# 3. Try the most recently used port from cache
if [ -z "$CONNECTED_PORT" ] && [ -f "$PORT_CACHE_FILE" ]; then
    LAST_PORT="$(tr -d '[:space:]' < "$PORT_CACHE_FILE")"
    if [[ "$LAST_PORT" =~ ^[0-9]+$ ]] && [ "$LAST_PORT" != "$CLI_PORT" ]; then
        echo "==> Trying most recent port ($LAST_PORT) for $ADB_HOST..."
        if try_connect "$LAST_PORT"; then
            CONNECTED_PORT="$LAST_PORT"
        else
            echo "⚠️  Most recent port $LAST_PORT did not respond."
        fi
    fi
fi

# 4. Prompt for a new port until connected
while [ -z "$CONNECTED_PORT" ]; do
    if [ ! -t 0 ]; then
        echo "❌ Could not connect to $ADB_HOST and stdin is not interactive to prompt for a new port." >&2
        exit 1
    fi

    read -r -p "Enter Wireless Debugging port for $ADB_HOST (or 'p' to pair, 'q' to quit): " INPUT
    INPUT="$(printf '%s' "$INPUT" | tr -d '[:space:]')"

    case "$INPUT" in
        q|Q|quit|exit)
            echo "Aborted."
            exit 1
            ;;
        p|P|pair)
            read -r -p "Enter pairing port for $ADB_HOST: " PAIR_PORT
            PAIR_PORT="$(printf '%s' "$PAIR_PORT" | tr -d '[:space:]')"
            read -r -p "Enter 6-digit pairing code: " PAIR_CODE
            PAIR_CODE="$(printf '%s' "$PAIR_CODE" | tr -d '[:space:]')"
            if [[ "$PAIR_PORT" =~ ^[0-9]+$ ]] && [ -n "$PAIR_CODE" ]; then
                "$ADB" pair "$ADB_HOST:$PAIR_PORT" "$PAIR_CODE" || true
            else
                echo "⚠️  Invalid pairing port or code."
            fi
            continue
            ;;
    esac

    # Allow pasting either "<port>" or "<ip>:<port>"
    PORT_CANDIDATE="${INPUT##*:}"
    if ! [[ "$PORT_CANDIDATE" =~ ^[0-9]+$ ]] || [ "$PORT_CANDIDATE" -lt 1 ] || [ "$PORT_CANDIDATE" -gt 65535 ]; then
        echo "⚠️  Invalid port: '$INPUT'. Enter a port number (1-65535)."
        continue
    fi

    if try_connect "$PORT_CANDIDATE"; then
        CONNECTED_PORT="$PORT_CANDIDATE"
    fi
done

DEVICE_ID="$ADB_HOST:$CONNECTED_PORT"
save_port "$CONNECTED_PORT"
echo "==> Connected to $DEVICE_ID (saved as most recent port)."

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
./gradlew "${GRADLE_ARGS[@]}" ${GRADLE_EXTRA_ARGS[@]+"${GRADLE_EXTRA_ARGS[@]}"}

APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
if [ ! -f "$APK_PATH" ]; then
    echo "❌ Expected APK not found at $APK_PATH" >&2
    exit 1
fi

# Reconnect once if the wireless session dropped during the build
if [ "$(get_device_state "$DEVICE_ID")" != "device" ]; then
    echo "==> Reconnecting to $DEVICE_ID..."
    if ! try_connect "$CONNECTED_PORT"; then
        echo "❌ Lost connection to $DEVICE_ID after build. APK built at: $APK_PATH" >&2
        exit 1
    fi
fi

echo "==> Installing APK to network device $DEVICE_ID..."
"$ADB" -s "$DEVICE_ID" install -r "$APK_PATH"

echo "==> Launching app on $DEVICE_ID..."
"$ADB" -s "$DEVICE_ID" shell am start -n "$PACKAGE_NAME/$MAIN_ACTIVITY"
echo "==> App successfully built, installed over Tailscale, and launched!"
