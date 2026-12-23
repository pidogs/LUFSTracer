#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cerrno>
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

#define LOG_TAG "LufsFfmpegJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int AVIO_BUF_SIZE = 64 * 1024;
constexpr float INV_128 = 1.0f / 128.0f;
constexpr float INV_32768 = 1.0f / 32768.0f;
constexpr double INV_2147483648 = 1.0 / 2147483648.0;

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
        if (r == 0) {
            break;
        }
        total += static_cast<int>(r);
        ctx->pos += r;
    }

    if (total == 0) {
        return AVERROR_EOF;
    }

    if (ctx->trackProgress && ctx->pos > ctx->maxPos) {
        ctx->maxPos = ctx->pos;
    }
    return total;
}

static int64_t fdSeekPacket(void* opaque, int64_t offset, int whence) {
    auto* ctx = static_cast<FdContext*>(opaque);
    if (!ctx || ctx->fd < 0) {
        return AVERROR(EINVAL);
    }

    if (whence == AVSEEK_SIZE) {
        return ctx->size >= 0 ? ctx->size : AVERROR(ENOSYS);
    }

    int baseWhence = whence & ~AVSEEK_FORCE;
    int64_t newPos = -1;
    switch (baseWhence) {
        case SEEK_SET:
            newPos = offset;
            break;
        case SEEK_CUR:
            newPos = ctx->pos + offset;
            break;
        case SEEK_END:
            if (ctx->size < 0) return AVERROR(ENOSYS);
            newPos = ctx->size + offset;
            break;
        default:
            return AVERROR(EINVAL);
    }

    if (newPos < 0) {
        return AVERROR(EINVAL);
    }
    if (ctx->size >= 0 && newPos > ctx->size) {
        newPos = ctx->size;
    }
    ctx->pos = newPos;
    return newPos;
}

/**
 * Maps FFmpeg native AV_CH_* speaker bitmask to Android AudioFormat.CHANNEL_OUT_* mask.
 * Bits 0..11 of FFmpeg (FL, FR, FC, LFE, BL, BR, FLC, FRC, BC, SL, SR, TC) align directly
 * with Android's CHANNEL_OUT_* shifted left by 2.
 */
static int64_t mapFfmpegChannelMaskToAndroid(const AVChannelLayout& layout) {
    if (layout.order != AV_CHANNEL_ORDER_NATIVE || layout.u.mask == 0) {
        return 0;
    }
    uint64_t ffMask = layout.u.mask;
    return static_cast<int64_t>((ffMask & 0xFFFULL) << 2);
}

struct DecoderSession {
    FdContext fdCtx;
    uint8_t* avioBuf = nullptr;
    AVIOContext* avioCtx = nullptr;
    AVFormatContext* fmtCtx = nullptr;
    AVCodecContext* codecCtx = nullptr;
    AVPacket* pkt = nullptr;
    AVFrame* frame = nullptr;

    int audioStreamIndex = -1;
    int sampleRate = 0;
    int channelCount = 0;
    int64_t androidChannelMask = 0;
    int64_t durationUs = 0;
    int64_t decodedFrames = 0;
    std::string codecLabel;

    bool inputEof = false;
    bool decoderDrained = false;

    std::vector<float> pending;
    size_t pendingOffset = 0;
    std::vector<float> staging;

    ~DecoderSession() {
        if (frame) av_frame_free(&frame);
        if (pkt) av_packet_free(&pkt);
        if (codecCtx) avcodec_free_context(&codecCtx);
        if (fmtCtx) {
            avformat_close_input(&fmtCtx);
        }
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

    void convertFrameToInterleavedFloats(const AVFrame* f, std::vector<float>& out) {
        const int nbSamples = f->nb_samples;
        const int ch = channelCount;
        if (nbSamples <= 0 || ch <= 0) return;

        const size_t totalSamples = static_cast<size_t>(nbSamples) * static_cast<size_t>(ch);
        const size_t base = out.size();
        out.resize(base + totalSamples);
        float* dst = out.data() + base;

        const auto fmt = static_cast<AVSampleFormat>(f->format);
        switch (fmt) {
            case AV_SAMPLE_FMT_FLTP: {
                if (ch == 2) {
                    const auto* c0 = reinterpret_cast<const float*>(f->extended_data[0]);
                    const auto* c1 = reinterpret_cast<const float*>(f->extended_data[1]);
                    for (int i = 0; i < nbSamples; ++i) {
                        dst[i * 2] = c0[i];
                        dst[i * 2 + 1] = c1[i];
                    }
                } else if (ch == 1) {
                    std::memcpy(dst, f->extended_data[0], totalSamples * sizeof(float));
                } else {
                    for (int i = 0; i < nbSamples; ++i) {
                        float* row = dst + static_cast<size_t>(i) * ch;
                        for (int c = 0; c < ch; ++c) {
                            const auto* src = reinterpret_cast<const float*>(f->extended_data[c]);
                            row[c] = src[i];
                        }
                    }
                }
                break;
            }
            case AV_SAMPLE_FMT_FLT: {
                std::memcpy(dst, f->data[0], totalSamples * sizeof(float));
                break;
            }
            case AV_SAMPLE_FMT_S16: {
                const auto* src = reinterpret_cast<const int16_t*>(f->data[0]);
                for (size_t i = 0; i < totalSamples; ++i) {
                    dst[i] = static_cast<float>(src[i]) * INV_32768;
                }
                break;
            }
            case AV_SAMPLE_FMT_S16P: {
                for (int i = 0; i < nbSamples; ++i) {
                    float* row = dst + static_cast<size_t>(i) * ch;
                    for (int c = 0; c < ch; ++c) {
                        const auto* src = reinterpret_cast<const int16_t*>(f->extended_data[c]);
                        row[c] = static_cast<float>(src[i]) * INV_32768;
                    }
                }
                break;
            }
            case AV_SAMPLE_FMT_S32: {
                const auto* src = reinterpret_cast<const int32_t*>(f->data[0]);
                for (size_t i = 0; i < totalSamples; ++i) {
                    dst[i] = static_cast<float>(static_cast<double>(src[i]) * INV_2147483648);
                }
                break;
            }
            case AV_SAMPLE_FMT_S32P: {
                for (int i = 0; i < nbSamples; ++i) {
                    float* row = dst + static_cast<size_t>(i) * ch;
                    for (int c = 0; c < ch; ++c) {
                        const auto* src = reinterpret_cast<const int32_t*>(f->extended_data[c]);
                        row[c] = static_cast<float>(static_cast<double>(src[i]) * INV_2147483648);
                    }
                }
                break;
            }
            case AV_SAMPLE_FMT_DBL: {
                const auto* src = reinterpret_cast<const double*>(f->data[0]);
                for (size_t i = 0; i < totalSamples; ++i) {
                    dst[i] = static_cast<float>(src[i]);
                }
                break;
            }
            case AV_SAMPLE_FMT_DBLP: {
                for (int i = 0; i < nbSamples; ++i) {
                    float* row = dst + static_cast<size_t>(i) * ch;
                    for (int c = 0; c < ch; ++c) {
                        const auto* src = reinterpret_cast<const double*>(f->extended_data[c]);
                        row[c] = static_cast<float>(src[i]);
                    }
                }
                break;
            }
            case AV_SAMPLE_FMT_U8: {
                const uint8_t* src = f->data[0];
                for (size_t i = 0; i < totalSamples; ++i) {
                    dst[i] = static_cast<float>(static_cast<int>(src[i]) - 128) * INV_128;
                }
                break;
            }
            case AV_SAMPLE_FMT_U8P: {
                for (int i = 0; i < nbSamples; ++i) {
                    float* row = dst + static_cast<size_t>(i) * ch;
                    for (int c = 0; c < ch; ++c) {
                        const uint8_t* src = f->extended_data[c];
                        row[c] = static_cast<float>(static_cast<int>(src[i]) - 128) * INV_128;
                    }
                }
                break;
            }
            default: {
                std::fill_n(dst, totalSamples, 0.0f);
                break;
            }
        }
    }

    int readFloats(int maxSamples) {
        if (maxSamples <= 0) return 0;
        staging.clear();
        if (staging.capacity() < static_cast<size_t>(maxSamples)) {
            staging.reserve(static_cast<size_t>(maxSamples));
        }

        // 1. Drain any pending overflow from the previous decoded frame
        if (pendingOffset < pending.size()) {
            const size_t avail = pending.size() - pendingOffset;
            const size_t take = std::min(avail, static_cast<size_t>(maxSamples));
            staging.insert(staging.end(), pending.begin() + pendingOffset, pending.begin() + pendingOffset + take);
            pendingOffset += take;
            if (pendingOffset >= pending.size()) {
                pending.clear();
                pendingOffset = 0;
            }
        }

        // 2. Decode frames until staging reaches maxSamples or EOF
        while (static_cast<int>(staging.size()) < maxSamples && !decoderDrained) {
            int ret = avcodec_receive_frame(codecCtx, frame);
            if (ret == 0) {
                if (frame->ch_layout.nb_channels == channelCount && frame->nb_samples > 0) {
                    decodedFrames += frame->nb_samples;
                    const size_t frameFloats = static_cast<size_t>(frame->nb_samples) * static_cast<size_t>(channelCount);
                    const size_t room = static_cast<size_t>(maxSamples) - staging.size();
                    if (frameFloats <= room) {
                        convertFrameToInterleavedFloats(frame, staging);
                    } else {
                        pending.clear();
                        pendingOffset = 0;
                        convertFrameToInterleavedFloats(frame, pending);
                        staging.insert(staging.end(), pending.begin(), pending.begin() + room);
                        pendingOffset = room;
                    }
                }
                av_frame_unref(frame);
                continue;
            }

            if (ret == AVERROR_EOF) {
                decoderDrained = true;
                break;
            }

            if (ret != AVERROR(EAGAIN)) {
                // Skip transient corrupt audio frame and keep decoding
                char errBuf[128];
                av_strerror(ret, errBuf, sizeof(errBuf));
                LOGW("avcodec_receive_frame warning: %s", errBuf);
                if (inputEof) {
                    decoderDrained = true;
                    break;
                }
            }

            // Need more input packets
            if (inputEof) {
                decoderDrained = true;
                break;
            }

            bool sentPacket = false;
            while (!sentPacket) {
                int readRet = av_read_frame(fmtCtx, pkt);
                if (readRet < 0) {
                    // End of file or stream error -> flush decoder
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
                        // On invalid/corrupt packet data, continue to next packet
                    } else {
                        av_packet_unref(pkt);
                    }
                }
            }
        }

        return static_cast<int>(staging.size());
    }

    float getProgress() const {
        if (fdCtx.size > fdCtx.startPos && fdCtx.maxPos >= fdCtx.startPos) {
            double span = static_cast<double>(fdCtx.size - fdCtx.startPos);
            double done = static_cast<double>(fdCtx.maxPos - fdCtx.startPos);
            double frac = done / span;
            if (frac < 0.0) frac = 0.0;
            if (frac > 0.999) frac = 0.999;
            return static_cast<float>(frac);
        }
        if (durationUs > 0 && sampleRate > 0) {
            double expectedFrames = (static_cast<double>(durationUs) / 1000000.0) * static_cast<double>(sampleRate);
            if (expectedFrames > 0.0) {
                double frac = static_cast<double>(decodedFrames) / expectedFrames;
                if (frac < 0.0) frac = 0.0;
                if (frac > 0.999) frac = 0.999;
                return static_cast<float>(frac);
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
        char errBuf[128];
        av_strerror(ret, errBuf, sizeof(errBuf));
        LOGW("avformat_open_input failed: %s", errBuf);
        return 0;
    }

    ret = avformat_find_stream_info(session->fmtCtx, nullptr);
    if (ret < 0) {
        char errBuf[128];
        av_strerror(ret, errBuf, sizeof(errBuf));
        LOGW("avformat_find_stream_info failed: %s", errBuf);
        return 0;
    }

    const AVCodec* decoder = nullptr;
    int streamIdx = av_find_best_stream(session->fmtCtx, AVMEDIA_TYPE_AUDIO, -1, -1, &decoder, 0);
    if (streamIdx < 0 || !decoder) {
        LOGW("No supported audio stream found (ret=%d)", streamIdx);
        return 0;
    }

    // Prefer floating-point MP3 decoder for speed and full precision
    if (decoder->id == AV_CODEC_ID_MP3) {
        const AVCodec* mp3Float = avcodec_find_decoder_by_name("mp3float");
        if (mp3Float) decoder = mp3Float;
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

    // Keep decoder single-threaded to avoid per-packet thread sync overhead on audio
    session->codecCtx->thread_count = 1;

    ret = avcodec_open2(session->codecCtx, decoder, nullptr);
    if (ret < 0) {
        char errBuf[128];
        av_strerror(ret, errBuf, sizeof(errBuf));
        LOGW("avcodec_open2 (%s) failed: %s", decoder->name, errBuf);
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

    // Begin byte progress tracking after container header probing finishes
    session->fdCtx.startPos = session->fdCtx.pos;
    session->fdCtx.maxPos = session->fdCtx.pos;
    session->fdCtx.trackProgress = true;

    const char* fmtName = (session->fmtCtx->iformat && session->fmtCtx->iformat->name)
        ? session->fmtCtx->iformat->name
        : "unknown";
    session->codecLabel = std::string(decoder->name) + " / " + fmtName;

    LOGI("Opened FFmpeg decoder: %s, sr=%d, ch=%d, mask=0x%llx, durUs=%lld, size=%lld",
         session->codecLabel.c_str(),
         session->sampleRate,
         session->channelCount,
         static_cast<unsigned long long>(session->androidChannelMask),
         static_cast<long long>(session->durationUs),
         static_cast<long long>(session->fdCtx.size));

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
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeReadFloats(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jfloatArray dst,
    jint maxSamples
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    if (!session || !dst || maxSamples <= 0) return -1;

    const int produced = session->readFloats(maxSamples);
    if (produced > 0) {
        env->SetFloatArrayRegion(dst, 0, produced, session->staging.data());
    }
    return produced;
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

extern "C" JNIEXPORT void JNICALL
Java_com_pidog_lufstracer_NativeAudioDecoder_nativeClose(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* session = reinterpret_cast<DecoderSession*>(handle);
    delete session;
}
