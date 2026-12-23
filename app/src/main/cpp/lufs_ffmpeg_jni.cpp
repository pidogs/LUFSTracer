#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <string>
#include <unistd.h>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/samplefmt.h>
}

#include "lufs_dsp.hpp"

#define LOG_TAG "LufsFfmpegJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int AVIO_BUF_SIZE = 64 * 1024;
constexpr double INV_128 = 1.0 / 128.0;
constexpr double INV_32768 = 1.0 / 32768.0;
constexpr double INV_2147483648 = 1.0 / 2147483648.0;

static inline int64_t nowNs() {
    using namespace std::chrono;
    return duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count();
}

static std::string ffmpegErrString(int err) {
    char buf[128];
    av_strerror(err, buf, sizeof(buf));
    return std::string(buf);
}

static jdoubleArray toJDoubleArray(JNIEnv* env, const std::vector<double>& vec) {
    jdoubleArray out = env->NewDoubleArray(static_cast<jsize>(vec.size()));
    if (!out) return nullptr;
    if (!vec.empty()) {
        env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(vec.size()), vec.data());
    }
    return out;
}

template <typename SampleT, typename ConvertFn>
static inline double fillTileStrided(
    const SampleT* src,
    int stride,
    double* dst,
    int len,
    ConvertFn&& toDouble
) {
    double maxAbs = 0.0;
    for (int i = 0; i < len; ++i) {
        const double v = toDouble(src[static_cast<size_t>(i) * stride]);
        dst[i] = v;
        const double a = std::fabs(v);
        if (a > maxAbs) maxAbs = a;
    }
    return maxAbs;
}

static inline double fillTileS16Strided(const int16_t* src, int stride, double* dst, int len) {
    int maxInt = 0;
    for (int i = 0; i < len; ++i) {
        const int v = src[static_cast<size_t>(i) * stride];
        const int a = v < 0 ? -v : v;
        if (a > maxInt) maxInt = a;
        dst[i] = static_cast<double>(v) * INV_32768;
    }
    return static_cast<double>(maxInt) * INV_32768;
}

/**
 * Converts `tileLen` samples of channel `ch` starting at frame `offset` from an FFmpeg
 * AVFrame into `dst`, returning the tile's maximum absolute sample value.
 */
static double convertChannelTile(
    const AVFrame* f,
    AVSampleFormat fmt,
    int ch,
    int totalCh,
    int offset,
    double* dst,
    int tileLen
) {
    const bool planar = av_sample_fmt_is_planar(fmt) != 0;
    const int stride = planar ? 1 : totalCh;
    const uint8_t* baseBytes = planar ? f->extended_data[ch] : f->data[0];
    const size_t startElem = planar ? static_cast<size_t>(offset)
                                    : static_cast<size_t>(offset) * totalCh + ch;

    switch (fmt) {
        case AV_SAMPLE_FMT_S16:
        case AV_SAMPLE_FMT_S16P:
            return fillTileS16Strided(
                reinterpret_cast<const int16_t*>(baseBytes) + startElem, stride, dst, tileLen
            );
        case AV_SAMPLE_FMT_S32:
        case AV_SAMPLE_FMT_S32P:
            return fillTileStrided(
                reinterpret_cast<const int32_t*>(baseBytes) + startElem, stride, dst, tileLen,
                [](int32_t s) { return static_cast<double>(s) * INV_2147483648; }
            );
        case AV_SAMPLE_FMT_FLT:
        case AV_SAMPLE_FMT_FLTP:
            return fillTileStrided(
                reinterpret_cast<const float*>(baseBytes) + startElem, stride, dst, tileLen,
                [](float s) { return static_cast<double>(s); }
            );
        case AV_SAMPLE_FMT_DBL:
        case AV_SAMPLE_FMT_DBLP:
            return fillTileStrided(
                reinterpret_cast<const double*>(baseBytes) + startElem, stride, dst, tileLen,
                [](double s) { return s; }
            );
        case AV_SAMPLE_FMT_U8:
        case AV_SAMPLE_FMT_U8P:
            return fillTileStrided(
                baseBytes + startElem, stride, dst, tileLen,
                [](uint8_t s) { return static_cast<double>(static_cast<int>(s) - 128) * INV_128; }
            );
        default:
            std::fill_n(dst, tileLen, 0.0);
            return 0.0;
    }
}

struct FdContext {
    int fd = -1;
    int64_t pos = 0;
    int64_t size = -1;
    int64_t startPos = 0;
    int64_t maxPos = 0;
    bool trackProgress = false;
};

static int fdReadPacket(void* opaque, uint8_t* buf, int bufSize) {
    auto* ctx = static_cast<FdContext*>(opaque);
    if (!ctx || ctx->fd < 0 || bufSize <= 0) {
        return AVERROR(EINVAL);
    }

    int total = 0;
    while (total < bufSize) {
        ssize_t r = pread64(ctx->fd, buf + total, static_cast<size_t>(bufSize - total), ctx->pos);
        if (r < 0) {
            if (errno == EINTR) continue;
            return total > 0 ? total : AVERROR(errno);
        }
        if (r == 0) break;
        total += static_cast<int>(r);
        ctx->pos += r;
    }

    if (total == 0) return AVERROR_EOF;
    if (ctx->trackProgress && ctx->pos > ctx->maxPos) {
        ctx->maxPos = ctx->pos;
    }
    return total;
}

static int64_t fdSeekPacket(void* opaque, int64_t offset, int whence) {
    auto* ctx = static_cast<FdContext*>(opaque);
    if (!ctx || ctx->fd < 0) return AVERROR(EINVAL);
    if (whence == AVSEEK_SIZE) {
        return ctx->size >= 0 ? ctx->size : AVERROR(ENOSYS);
    }

    int64_t newPos = -1;
    switch (whence & ~AVSEEK_FORCE) {
        case SEEK_SET: newPos = offset; break;
        case SEEK_CUR: newPos = ctx->pos + offset; break;
        case SEEK_END:
            if (ctx->size < 0) return AVERROR(ENOSYS);
            newPos = ctx->size + offset;
            break;
        default: return AVERROR(EINVAL);
    }

    if (newPos < 0) return AVERROR(EINVAL);
    if (ctx->size >= 0 && newPos > ctx->size) newPos = ctx->size;
    ctx->pos = newPos;
    return newPos;
}

static int64_t mapFfmpegChannelMaskToAndroid(const AVChannelLayout& layout) {
    if (layout.order != AV_CHANNEL_ORDER_NATIVE || layout.u.mask == 0) return 0;
    return static_cast<int64_t>((layout.u.mask & 0xFFFULL) << 2);
}

struct DecoderSession {
    FdContext fdCtx;
    uint8_t* avioBuf = nullptr;
    AVIOContext* avioCtx = nullptr;
    AVFormatContext* fmtCtx = nullptr;
    AVCodecContext* codecCtx = nullptr;
    AVPacket* pkt = nullptr;
    AVFrame* frame = nullptr;
    std::unique_ptr<lufs::LufsDspCore> dsp;

    int audioStreamIndex = -1;
    int sampleRate = 0;
    int channelCount = 0;
    int64_t androidChannelMask = 0;
    int64_t durationUs = 0;
    int64_t decodedFrames = 0;
    int64_t decodeTimeNs = 0;
    int64_t dspTimeNs = 0;
    std::string codecLabel;

    bool inputEof = false;
    bool decoderDrained = false;

    ~DecoderSession() {
        if (frame) av_frame_free(&frame);
        if (pkt) av_packet_free(&pkt);
        if (codecCtx) avcodec_free_context(&codecCtx);
        if (fmtCtx) avformat_close_input(&fmtCtx);
        if (avioCtx) {
            av_freep(&avioCtx->buffer);
            avio_context_free(&avioCtx);
        } else if (avioBuf) {
            av_free(avioBuf);
        }
        if (fdCtx.fd >= 0) {
            close(fdCtx.fd);
            fdCtx.fd = -1;
        }
    }

    void feedFrameToDsp(const AVFrame* f) {
        const int nbSamples = f->nb_samples;
        const int ch = channelCount;
        if (nbSamples <= 0 || ch <= 0 || !dsp) return;

        const auto fmt = static_cast<AVSampleFormat>(f->format);
        // Zero-copy hot path for planar float (AAC, MP3float, Vorbis, Opus)
        if (fmt == AV_SAMPLE_FMT_FLTP) {
            dsp->processPlanarFloats(
                reinterpret_cast<const float* const*>(f->extended_data),
                nbSamples
            );
            return;
        }

        // Tiled conversion straight into L1-resident double tiles (zero intermediate heap allocs)
        constexpr int TILE = lufs::LufsDspCore::TILE_FRAMES;
        for (int offset = 0; offset < nbSamples; offset += TILE) {
            const int tileLen = std::min(TILE, nbSamples - offset);
            if (ch == 2) {
                double* t0 = dsp->scratchTile(0);
                double* t1 = dsp->scratchTile(1);
                const double max0 = convertChannelTile(f, fmt, 0, 2, offset, t0, tileLen);
                const double max1 = convertChannelTile(f, fmt, 1, 2, offset, t1, tileLen);
                dsp->processStereoTilesDoubles(t0, max0, t1, max1, tileLen);
            } else {
                for (int c = 0; c < ch; ++c) {
                    double* dst = dsp->scratchTile(c);
                    const double maxAbs = convertChannelTile(f, fmt, c, ch, offset, dst, tileLen);
                    dsp->processChannelTileDoubles(c, dst, tileLen, maxAbs);
                }
            }
        }
    }

    int analyzeStep(int targetFrames) {
        if (decoderDrained) return 0;

        int framesThisStep = 0;
        while (framesThisStep < targetFrames && !decoderDrained) {
            const int64_t tDec0 = nowNs();
            int ret = avcodec_receive_frame(codecCtx, frame);
            decodeTimeNs += nowNs() - tDec0;

            if (ret == 0) {
                if (frame->ch_layout.nb_channels == channelCount && frame->nb_samples > 0) {
                    const int64_t tDsp0 = nowNs();
                    feedFrameToDsp(frame);
                    dspTimeNs += nowNs() - tDsp0;
                    decodedFrames += frame->nb_samples;
                    framesThisStep += frame->nb_samples;
                }
                av_frame_unref(frame);
                continue;
            }

            if (ret == AVERROR_EOF) {
                decoderDrained = true;
                break;
            }

            if (ret != AVERROR(EAGAIN)) {
                LOGW("avcodec_receive_frame warning: %s", ffmpegErrString(ret).c_str());
                if (inputEof) {
                    decoderDrained = true;
                    break;
                }
            }

            if (inputEof) {
                decoderDrained = true;
                break;
            }

            bool sentPacket = false;
            const int64_t tRead0 = nowNs();
            while (!sentPacket) {
                int readRet = av_read_frame(fmtCtx, pkt);
                if (readRet < 0) {
                    inputEof = true;
                    avcodec_send_packet(codecCtx, nullptr);
                    sentPacket = true;
                } else {
                    if (pkt->stream_index == audioStreamIndex) {
                        int sendRet = avcodec_send_packet(codecCtx, pkt);
                        av_packet_unref(pkt);
                        if (sendRet == 0 || sendRet == AVERROR(EAGAIN)) {
                            sentPacket = true;
                        }
                    } else {
                        av_packet_unref(pkt);
                    }
                }
            }
            decodeTimeNs += nowNs() - tRead0;
        }

        return decoderDrained ? 0 : 1;
    }

    float getProgress() const {
        if (fdCtx.size > fdCtx.startPos && fdCtx.maxPos >= fdCtx.startPos) {
            const double span = static_cast<double>(fdCtx.size - fdCtx.startPos);
            const double done = static_cast<double>(fdCtx.maxPos - fdCtx.startPos);
            return static_cast<float>(std::clamp(done / span, 0.0, 0.999));
        }
        if (durationUs > 0 && sampleRate > 0) {
            const double expectedFrames = (static_cast<double>(durationUs) / 1000000.0) * static_cast<double>(sampleRate);
            if (expectedFrames > 0.0) {
                return static_cast<float>(std::clamp(static_cast<double>(decodedFrames) / expectedFrames, 0.0, 0.999));
            }
        }
        return -1.0f;
    }
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeOpen(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint fd,
    jlong fileSize
) {
    av_log_set_level(AV_LOG_ERROR);

    auto session = std::make_unique<DecoderSession>();
    int dupFd = dup(fd);
    if (dupFd < 0) {
        LOGE("dup(fd=%d) failed: errno=%d", fd, errno);
        return 0;
    }

    session->fdCtx.fd = dupFd;
    session->fdCtx.pos = 0;
    if (fileSize > 0) {
        session->fdCtx.size = fileSize;
    } else {
        off64_t endPos = lseek64(dupFd, 0, SEEK_END);
        session->fdCtx.size = (endPos > 0) ? static_cast<int64_t>(endPos) : -1;
        lseek64(dupFd, 0, SEEK_SET);
    }

    session->avioBuf = static_cast<uint8_t*>(av_malloc(AVIO_BUF_SIZE));
    if (!session->avioBuf) {
        LOGE("av_malloc failed for AVIO buffer");
        return 0;
    }

    session->avioCtx = avio_alloc_context(
        session->avioBuf,
        AVIO_BUF_SIZE,
        0,
        &session->fdCtx,
        &fdReadPacket,
        nullptr,
        &fdSeekPacket
    );
    if (!session->avioCtx) {
        LOGE("avio_alloc_context failed");
        return 0;
    }

    session->fmtCtx = avformat_alloc_context();
    if (!session->fmtCtx) {
        LOGE("avformat_alloc_context failed");
        return 0;
    }
    session->fmtCtx->pb = session->avioCtx;
    session->fmtCtx->flags |= AVFMT_FLAG_CUSTOM_IO;

    int ret = avformat_open_input(&session->fmtCtx, nullptr, nullptr, nullptr);
    if (ret < 0) {
        LOGW("avformat_open_input failed: %s", ffmpegErrString(ret).c_str());
        return 0;
    }

    ret = avformat_find_stream_info(session->fmtCtx, nullptr);
    if (ret < 0) {
        LOGW("avformat_find_stream_info failed: %s", ffmpegErrString(ret).c_str());
        return 0;
    }

    const AVCodec* decoder = nullptr;
    int streamIdx = av_find_best_stream(session->fmtCtx, AVMEDIA_TYPE_AUDIO, -1, -1, &decoder, 0);
    if (streamIdx < 0 || !decoder) {
        LOGW("No supported audio stream found (ret=%d)", streamIdx);
        return 0;
    }

    if (decoder->id == AV_CODEC_ID_MP3) {
        if (const AVCodec* mp3Float = avcodec_find_decoder_by_name("mp3float")) {
            decoder = mp3Float;
        }
    }

    AVStream* stream = session->fmtCtx->streams[streamIdx];
    session->audioStreamIndex = streamIdx;

    session->codecCtx = avcodec_alloc_context3(decoder);
    if (!session->codecCtx) {
        LOGE("avcodec_alloc_context3 failed");
        return 0;
    }

    ret = avcodec_parameters_to_context(session->codecCtx, stream->codecpar);
    if (ret < 0) {
        LOGE("avcodec_parameters_to_context failed");
        return 0;
    }

    session->codecCtx->thread_count = 1;

    ret = avcodec_open2(session->codecCtx, decoder, nullptr);
    if (ret < 0) {
        LOGW("avcodec_open2 (%s) failed: %s", decoder->name, ffmpegErrString(ret).c_str());
        return 0;
    }

    session->sampleRate = session->codecCtx->sample_rate;
    session->channelCount = session->codecCtx->ch_layout.nb_channels;
    if (session->sampleRate <= 0 || session->channelCount <= 0) {
        LOGW("Invalid audio params: sr=%d ch=%d", session->sampleRate, session->channelCount);
        return 0;
    }

    session->androidChannelMask = mapFfmpegChannelMaskToAndroid(session->codecCtx->ch_layout);

    if (session->fmtCtx->duration != AV_NOPTS_VALUE && session->fmtCtx->duration > 0) {
        session->durationUs = av_rescale_q(session->fmtCtx->duration, AV_TIME_BASE_Q, AVRational{1, 1000000});
    } else if (stream->duration != AV_NOPTS_VALUE && stream->duration > 0) {
        session->durationUs = av_rescale_q(stream->duration, stream->time_base, AVRational{1, 1000000});
    } else {
        session->durationUs = 0;
    }

    session->pkt = av_packet_alloc();
    session->frame = av_frame_alloc();
    if (!session->pkt || !session->frame) {
        LOGE("Failed to allocate AVPacket / AVFrame");
        return 0;
    }

    session->dsp = std::make_unique<lufs::LufsDspCore>(session->sampleRate, session->channelCount);

    session->fdCtx.startPos = session->fdCtx.pos;
    session->fdCtx.maxPos = session->fdCtx.pos;
    session->fdCtx.trackProgress = true;

    const char* fmtName = (session->fmtCtx->iformat && session->fmtCtx->iformat->name)
        ? session->fmtCtx->iformat->name
        : "unknown";
    session->codecLabel = std::string(decoder->name) + " / " + fmtName;

    LOGI("Opened FFmpeg+NativeDSP: %s, sr=%d, ch=%d, mask=0x%llx, durUs=%lld, size=%lld, neon=%d",
         session->codecLabel.c_str(),
         session->sampleRate,
         session->channelCount,
         static_cast<unsigned long long>(session->androidChannelMask),
         static_cast<long long>(session->durationUs),
         static_cast<long long>(session->fdCtx.size),
         LUFS_HAS_ARM64_NEON);

    return reinterpret_cast<jlong>(session.release());
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetStreamInfo(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session) return nullptr;

    jlong info[4] = {
        static_cast<jlong>(session->sampleRate),
        static_cast<jlong>(session->channelCount),
        static_cast<jlong>(session->androidChannelMask),
        static_cast<jlong>(session->durationUs)
    };
    jlongArray out = env->NewLongArray(4);
    if (!out) return nullptr;
    env->SetLongArrayRegion(out, 0, 4, info);
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetCodecLabel(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session) return env->NewStringUTF("unknown");
    return env->NewStringUTF(session->codecLabel.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeAnalyzeStep(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint targetFrames
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session || targetFrames <= 0) return -1;
    return session->analyzeStep(targetFrames);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetProgress(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session) return -1.0f;
    return session->getProgress();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetTotalFrames(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session) return 0L;
    return static_cast<jlong>(session->decodedFrames);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetTimingMs(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session) return nullptr;
    jlong timings[2] = {
        static_cast<jlong>(session->decodeTimeNs / 1000000LL),
        static_cast<jlong>(session->dspTimeNs / 1000000LL)
    };
    jlongArray out = env->NewLongArray(2);
    if (!out) return nullptr;
    env->SetLongArrayRegion(out, 0, 2, timings);
    return out;
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetChannelPowers(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jint ch
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session || !session->dsp || ch < 0 || ch >= session->channelCount) return nullptr;
    return toJDoubleArray(env, session->dsp->channelPowers(ch));
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetTruePeakLin(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session || !session->dsp) return nullptr;
    return toJDoubleArray(env, session->dsp->truePeakLin());
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeGetSamplePeakLin(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session || !session->dsp) return nullptr;
    return toJDoubleArray(env, session->dsp->samplePeakLin());
}

extern "C" JNIEXPORT void JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeClose(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    delete reinterpret_cast<DecoderSession*>(handle);
}
