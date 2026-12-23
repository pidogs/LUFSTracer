# LUFS Tracer

LUFS Tracer is an Android app that measures ITU-R BS.1770 loudness and true peak on local audio files. Everything runs offline on the phone using Kotlin, Jetpack Compose, and a stripped native C++17 / FFmpeg NDK engine.

Check master levels, long recordings, or surround stems right on Android without moving files to a desktop DAW or uploading them anywhere.

## What it measures

- **Integrated loudness.** Two-stage K-weighting filters feed 400 ms blocks stepping every 100 ms. An absolute gate drops blocks below -70 LUFS, and a relative gate drops blocks more than 10 LU below the first-pass mean.
- **True peak and sample peak.** `TruePeakDetector` runs the ITU-R BS.1770-5 Annex 2 48th-order, 4-phase polyphase FIR filter at 4x oversampling to report dBTP next to raw dBFS sample peaks.
- **Short-term and momentary max.** Reports the loudest 3 s sliding window and the loudest 400 ms block in LUFS.
- **Dynamic range, PLR, and PSR.** Computes the 95th minus 10th percentile spread of 3 s short-term loudness in LU, plus peak-to-loudness and peak-to-short-term ratios.
- **Balance and thresholds.** Reports the relative gate threshold in dBFS and the L/R loudness shift in dB for files with two or more channels.
- **Interactive short-term timeline and histogram.** Zoomable, pannable Compose Canvases plot 3 s short-term loudness over time (with O(1) prefix-sum envelope downsampling and target LUFS reference presets) and as a 0.1 dB bucketed histogram, both with fullscreen view mode.
- **Per-channel tabs.** Switch between combined results and individual tabs for mono, stereo, 5.1, or 7.1 tracks. Front and center channels carry a 1.0x weight, surround channels carry 1.41x, and LFE channels stay at 0.0x in combined loudness. LFE tabs still report their own measurements, and overall true peak includes LFE.

## Formats and decoding

The document picker accepts MP3, WAV, MP4/M4A, AAC, FLAC, OGG, WebM (Opus/Vorbis), Opus, and Matroska (`.mka`).

- **Primary path — Native FFmpeg + C++17/NEON (`liblufs_ffmpeg.so`):** A minimal, LGPL v2.1+, audio-only FFmpeg 7.1.5 build (`libavformat`, `libavcodec`, `libswresample`, `libavutil`, ~1.7 MB stripped for `arm64-v8a`) decodes AAC-LC, HE-AAC v1/v2 (including 5.1/7.1), MP3 (`mp3float`), FLAC, Vorbis, Opus, ALAC, AC3/EAC3, and 16/24/32-bit int/float WAV/AIFF in-process. A custom `AVIOContext` reads directly from Android's `ParcelFileDescriptor` via `pread64`/`lseek64` with zero temp files and zero cross-process Binder IPC.
- **Automatic fallback chain:** If the native library is unavailable for an ABI or encounters an unsupported format, `AudioDecoder` falls back to a direct Kotlin 16-bit PCM WAV streaming reader (`WavHeaderParser`) and finally to Android `MediaExtractor` + `MediaCodec` (preferring in-process `*.inproc.*` Codec2 decoders when exposed by the device).

## How the analyzer stays fast

Traditional Android `MediaCodec` audio scanning bottlenecks on hundreds of thousands of per-frame Binder IPC round-trips to `media.swcodec`. LUFS Tracer eliminates both IPC and per-chunk audio copies:

- **Zero-copy native decode + DSP:** FFmpeg decodes planar float formats (`AV_SAMPLE_FMT_FLTP`, used by AAC, MP3, Vorbis, and Opus) straight into `lufs::LufsDspCore` (`app/src/main/cpp/lufs_dsp.hpp`) inside C++ with no interleaving and no JNI audio buffer copies. Only the compact 400 ms per-channel block powers and linear peaks cross JNI at completion.
- **ARM64 NEON stereo K-weighting:** For stereo tracks on `arm64-v8a`, `LufsDspCore` runs both channels' Direct Form II Transposed K-weighting biquads and sub-block sum-of-squares in lockstep using 128-bit `float64x2_t` NEON FMA instructions at full IEEE-754 double precision.
- **Tile-level TruePeak skipping:** Both the C++ and Kotlin `TruePeakDetector` implementations use the exact maximum phase L1 norm of the 48-tap FIR (`2.022827`), skipping the 4,096-sample tile scan whenever `tileMaxAbs <= currentPeak * 0.494` and no FIR tail is active. Unit and golden tests verify agreement to `1e-12` dB.
- **Throughput:** On a Pixel 9a (Tensor G4), 35-to-83-minute stereo M4A files decode and analyze at **~1,000x realtime** (~2.1 s for 35 min, ~4.5 s for 82.6 min) in ~160 MB total PSS.
- **Chunked cancellation & progress:** Native analysis runs in ~4-second audio steps (~4 ms wall time per step) so coroutine cancellation is immediate and progress updates smoothly.

## Caching and progress tracking

All analysis results and recent history live in a single SQLite database (`lufs_tracer_cache.db`, schema v4):

- Before decoding, `AudioViewModel` hashes the file's first 100 KB with SHA-256 on `Dispatchers.IO` and checks `file_analysis_cache`. A cache hit loads the saved `DecodedAudioInfo` immediately and bumps the entry's timestamp.
- Indexed summary columns (`integrated_lufs`, `true_peak`, `processing_time_ms`, `timestamp`) power the Recent Files home screen directly without reading or parsing JSON.
- The 3 s `shortTermTimeline` array is stored in a compact little-endian binary `BLOB` column (`short_term_timeline_blob`) instead of JSON text, keeping database rows small and reads under a few milliseconds.
- The top-bar overflow menu lets you pause the cache until app restart when you want a fresh run, or clear the database.

`EtaEstimator` tracks real byte-position throughput over a 10 s sliding window, waits through startup jitter, adds a 25% early buffer that tapers to zero by 85%, and applies asymmetric exponential smoothing so estimates glide smoothly even on VBR MP3s or WebM streams without duration headers.

While decoding runs, the screen stays awake and the app posts a low-priority progress notification if notification permission is granted. You can cancel from the active screen or with the system back button.

## Trade-offs and notes

- **100 KB cache hashes.** Hashing only the first 100 KB keeps cache lookups fast on multi-gigabyte files, though two files with identical opening 100 KB bytes will collide. Pause the DB from the overflow menu or tap Re-analyze to force a fresh scan on an edited file.
- **Dynamic range calculation.** Dynamic range measures the raw 95th minus 10th percentile of all 3 s short-term values and does not apply EBU Tech 3342 relative gating to the short-term series.
- **LGPL FFmpeg compliance.** The bundled audio-only FFmpeg is built strictly under LGPL v2.1+ (no `--enable-gpl` or `--enable-nonfree` components) and is reproducible via `scripts/buildFfmpegAndroid.sh`.

## Building and testing

The app requires Android 8.0 or newer (min SDK 26, compile/target SDK 36) and builds with Gradle 9.4.1, Android Gradle Plugin 9.2.1, Kotlin 2.2.10, JDK 21, Android NDK, and CMake 3.22.1.

### NixOS / Nix dev shell (recommended)

`nix/flake.nix` provides JDK 21, Android SDK 36, Android NDK, CMake 3.22.1, `adb`, and FFmpeg 7.1.5 source automatically:

```bash
# Build minimal audio-only FFmpeg static libraries (arm64-v8a by default; pass --all-abis for arm64-v8a/armeabi-v7a/x86_64)
./scripts/buildFfmpegAndroid.sh

# Build debug APK, install, and launch on a connected device (auto-builds FFmpeg if missing)
./scripts/buildAndUpload.sh

# Or deploy over Tailscale / Wireless ADB
./scripts/networkBuildAndUpload.sh

# Run all JVM unit tests
./scripts/test.sh
```

### Standard Gradle build

Point `sdk.dir` in `local.properties` at an Android SDK with NDK and CMake 3.22.1 installed, run `./scripts/buildFfmpegAndroid.sh` once (with `ANDROID_NDK_ROOT` and `FFMPEG_SRC` set), then:

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

`LufsAnalyzerTest`, `TruePeakDetectorTest`, `EtaEstimatorTest`, `LufsTimelineMathTest`, `LufsHistogramMathTest`, and `AnalysisVersionTest` verify golden loudness/true-peak outputs across mono, stereo, and 5.1 surround signals at 22,050–96,000 Hz, odd chunk boundaries, PCM-16 equivalence, multithreaded determinism, timeline/histogram math, and SQLite timeline BLOB round-tripping.
