#!/usr/bin/env bash
set -euo pipefail

# Build minimal, LGPLv2.1+, audio-only FFmpeg static libraries for Android NDK.
# Supports: M4A/MP4 (AAC-LC, HE-AAC v1/v2, ALAC), raw AAC, MP3, FLAC, OGG/WebM/MKV
# (Vorbis, Opus, AAC, FLAC), WAV/AIFF (16/24/32-bit int & float), AC3/EAC3.
#
# Output: app/src/main/cpp/third_party/ffmpeg/<abi>/{include,lib}

SCRIPT_PATH="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"

in_nix_dev_shell() {
    [ -n "${ANDROID_NDK_ROOT:-}" ] &&
        [ -d "${ANDROID_NDK_ROOT}/toolchains/llvm/prebuilt" ] &&
        [ -n "${FFMPEG_SRC:-}" ]
}

if ! in_nix_dev_shell && command -v nix >/dev/null 2>&1; then
    exec nix develop path:./nix --command "$SCRIPT_PATH" "$@"
fi

ABIS="${ABIS:-arm64-v8a}"
API_LEVEL="${API_LEVEL:-26}"
OUT_BASE="$PROJECT_ROOT/app/src/main/cpp/third_party/ffmpeg"

while [ $# -gt 0 ]; do
    case "$1" in
        --abis)
            ABIS="$2"
            shift 2
            ;;
        --all-abis)
            ABIS="arm64-v8a armeabi-v7a x86_64"
            shift
            ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

NDK_ROOT="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}"
if [ -z "$NDK_ROOT" ] || [ ! -d "$NDK_ROOT" ]; then
    echo "Error: ANDROID_NDK_ROOT not found." >&2
    exit 1
fi

HOST_TAG="linux-x86_64"
TOOLCHAIN="$NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG"
if [ ! -d "$TOOLCHAIN" ]; then
    echo "Error: NDK LLVM toolchain not found at $TOOLCHAIN" >&2
    exit 1
fi

if [ -z "${FFMPEG_SRC:-}" ] || [ ! -e "$FFMPEG_SRC" ]; then
    echo "Error: FFMPEG_SRC not set or missing. Run inside 'nix develop path:./nix' or set FFMPEG_SRC." >&2
    exit 1
fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/lufs-ffmpeg-build.XXXXXX")"
trap 'rm -rf "$WORK_DIR"' EXIT

echo "==> Extracting FFmpeg source from $FFMPEG_SRC..."
SRC_DIR="$WORK_DIR/src"
mkdir -p "$SRC_DIR"
if [ -d "$FFMPEG_SRC" ]; then
    cp -a "$FFMPEG_SRC/." "$SRC_DIR/"
else
    tar -xf "$FFMPEG_SRC" -C "$SRC_DIR" --strip-components=1
fi
chmod -R u+w "$SRC_DIR"

JOBS="$(nproc 2>/dev/null || echo 4)"

build_abi() {
    local ABI="$1"
    local ARCH=""
    local CPU=""
    local TRIPLE=""
    local CLANG_TARGET=""
    local EXTRA_FLAGS=()

    case "$ABI" in
        arm64-v8a)
            ARCH="aarch64"
            CPU="armv8-a"
            TRIPLE="aarch64-linux-android"
            CLANG_TARGET="aarch64-linux-android${API_LEVEL}"
            EXTRA_FLAGS+=(--enable-neon)
            ;;
        armeabi-v7a)
            ARCH="arm"
            CPU="armv7-a"
            TRIPLE="arm-linux-androideabi"
            CLANG_TARGET="armv7a-linux-androideabi${API_LEVEL}"
            EXTRA_FLAGS+=(--enable-neon --enable-thumb)
            ;;
        x86_64)
            ARCH="x86_64"
            CPU="x86-64"
            TRIPLE="x86_64-linux-android"
            CLANG_TARGET="x86_64-linux-android${API_LEVEL}"
            EXTRA_FLAGS+=(--disable-x86asm)
            ;;
        *)
            echo "Unsupported ABI: $ABI" >&2
            exit 1
            ;;
    esac

    local PREFIX="$OUT_BASE/$ABI"
    local BUILD_DIR="$WORK_DIR/build-$ABI"
    mkdir -p "$BUILD_DIR" "$PREFIX"

    echo "==> Configuring audio-only FFmpeg for $ABI (API $API_LEVEL)..."
    pushd "$BUILD_DIR" >/dev/null

    local CC="$TOOLCHAIN/bin/${CLANG_TARGET}-clang"
    local CXX="$TOOLCHAIN/bin/${CLANG_TARGET}-clang++"
    local AR="$TOOLCHAIN/bin/llvm-ar"
    local NM="$TOOLCHAIN/bin/llvm-nm"
    local RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
    local STRIP="$TOOLCHAIN/bin/llvm-strip"

    "$SRC_DIR/configure" \
        --prefix="$PREFIX" \
        --target-os=android \
        --arch="$ARCH" \
        --cpu="$CPU" \
        --enable-cross-compile \
        --cc="$CC" \
        --cxx="$CXX" \
        --ar="$AR" \
        --nm="$NM" \
        --ranlib="$RANLIB" \
        --strip="$STRIP" \
        --sysroot="$TOOLCHAIN/sysroot" \
        --extra-cflags="-O3 -fPIC -ffunction-sections -fdata-sections -DANDROID" \
        --extra-ldflags="-Wl,-z,max-page-size=16384" \
        --enable-static \
        --disable-shared \
        --enable-pic \
        --disable-debug \
        --disable-doc \
        --disable-programs \
        --disable-avdevice \
        --disable-swscale \
        --disable-avfilter \
        --disable-postproc \
        --disable-network \
        --disable-autodetect \
        --enable-zlib \
        --disable-everything \
        --enable-avformat \
        --enable-avcodec \
        --enable-avutil \
        --enable-swresample \
        --enable-demuxer=mov,aac,mp3,flac,ogg,matroska,wav,aiff \
        --enable-parser=aac,mpegaudio,flac,vorbis,opus,ac3 \
        --enable-decoder=aac,aac_latm,mp3float,mp3,flac,vorbis,opus,alac,ac3,eac3,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s24be,pcm_s32le,pcm_s32be,pcm_f32le,pcm_f32be,pcm_f64le,pcm_f64be,pcm_u8 \
        "${EXTRA_FLAGS[@]}"

    echo "==> Compiling FFmpeg for $ABI with -j$JOBS..."
    make -j"$JOBS"
    make install

    popd >/dev/null
    echo "==> Installed audio-only FFmpeg for $ABI into $PREFIX"
    ls -lh "$PREFIX/lib/"*.a
}

for abi in $ABIS; do
    build_abi "$abi"
done

echo "==> FFmpeg Android build complete!"
