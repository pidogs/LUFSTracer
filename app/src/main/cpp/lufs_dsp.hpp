#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#define LUFS_HAS_ARM64_NEON 1
#else
#define LUFS_HAS_ARM64_NEON 0
#endif

namespace lufs {

/**
 * Exact C++17 mirror of TruePeakDetector.kt (ITU-R BS.1770-5 Annex 2):
 * 48th-order, 4-phase polyphase FIR at 4x oversampling with exact L1-norm bounding
 * and tile-level maxAbs skipping.
 */
class TruePeakDetector {
public:
    static constexpr int TAPS_PER_PHASE = 12;
    static constexpr int HISTORY_LEN = TAPS_PER_PHASE - 1; // 11
    static constexpr double SAFE_INV_L1 = 0.494;

    static constexpr double P0_0  =  0.0017089843750;
    static constexpr double P0_1  =  0.0109863281250;
    static constexpr double P0_2  = -0.0196533203125;
    static constexpr double P0_3  =  0.0332031250000;
    static constexpr double P0_4  = -0.0594482421875;
    static constexpr double P0_5  =  0.1373291015625;
    static constexpr double P0_6  =  0.9721679687500;
    static constexpr double P0_7  = -0.1022949218750;
    static constexpr double P0_8  =  0.0476074218750;
    static constexpr double P0_9  = -0.0266113281250;
    static constexpr double P0_10 =  0.0148925781250;
    static constexpr double P0_11 = -0.0083007812500;

    static constexpr double P1_0  = -0.0291748046875;
    static constexpr double P1_1  =  0.0292968750000;
    static constexpr double P1_2  = -0.0517578125000;
    static constexpr double P1_3  =  0.0891113281250;
    static constexpr double P1_4  = -0.1665039062500;
    static constexpr double P1_5  =  0.4650878906250;
    static constexpr double P1_6  =  0.7797851562500;
    static constexpr double P1_7  = -0.2003173828125;
    static constexpr double P1_8  =  0.1015625000000;
    static constexpr double P1_9  = -0.0582275390625;
    static constexpr double P1_10 =  0.0330810546875;
    static constexpr double P1_11 = -0.0189208984375;

    explicit TruePeakDetector(int channelCount)
        : channelCount_(channelCount),
          tail_(channelCount * HISTORY_LEN, 0.0),
          boundaryScratch_(channelCount * HISTORY_LEN * 2, 0.0),
          hotCountdown_(channelCount, 0),
          truePeakLin_(channelCount, 0.0),
          samplePeakLin_(channelCount, 0.0) {}

    void processChannel(int ch, const double* samples, int numFrames, double tileMaxAbs = -1.0) {
        if (numFrames <= 0) return;

        double* hist = tail_.data() + static_cast<size_t>(ch) * HISTORY_LEN;
        int hot = hotCountdown_[ch];
        double tpMax = truePeakLin_[ch];
        double spMax = samplePeakLin_[ch];
        double thresh = tpMax * SAFE_INV_L1;

        // Fast tile-level skip: mathematically bit-identical to scanning every sample
        if (tileMaxAbs >= 0.0 && hot == 0 && tileMaxAbs <= thresh) {
            if (tileMaxAbs > spMax) samplePeakLin_[ch] = tileMaxAbs;
            if (numFrames >= HISTORY_LEN) {
                std::memcpy(hist, samples + (numFrames - HISTORY_LEN), HISTORY_LEN * sizeof(double));
            } else {
                std::memmove(hist, hist + numFrames, (HISTORY_LEN - numFrames) * sizeof(double));
                std::memcpy(hist + (HISTORY_LEN - numFrames), samples, numFrames * sizeof(double));
            }
            return;
        }

        double* sc = boundaryScratch_.data() + static_cast<size_t>(ch) * (HISTORY_LEN * 2);
        const int headLen = std::min(numFrames, HISTORY_LEN);

        std::memcpy(sc, hist, HISTORY_LEN * sizeof(double));
        std::memcpy(sc + HISTORY_LEN, samples, headLen * sizeof(double));

        // 1. Boundary head (stitched tail + head)
        scanRange(sc, HISTORY_LEN, HISTORY_LEN + headLen, hot, tpMax, spMax, thresh);

        // 2. Main contiguous body (direct indexing, zero copy)
        if (numFrames > HISTORY_LEN) {
            scanRange(samples, HISTORY_LEN, numFrames, hot, tpMax, spMax, thresh);
        }

        // 3. Save last 11 samples
        if (numFrames >= HISTORY_LEN) {
            std::memcpy(hist, samples + (numFrames - HISTORY_LEN), HISTORY_LEN * sizeof(double));
        } else {
            std::memcpy(hist, sc + numFrames, HISTORY_LEN * sizeof(double));
        }

        hotCountdown_[ch] = hot;
        truePeakLin_[ch] = tpMax;
        samplePeakLin_[ch] = spMax;
    }

    const std::vector<double>& truePeakLin() const { return truePeakLin_; }
    const std::vector<double>& samplePeakLin() const { return samplePeakLin_; }

private:
    static inline void scanRange(
        const double* buf,
        int startIdx,
        int endIdx,
        int& hot,
        double& tpMax,
        double& spMax,
        double& thresh
    ) {
        for (int p = startIdx; p < endIdx; ++p) {
            const double absSample = std::fabs(buf[p]);
            if (absSample > spMax) spMax = absSample;
            if (absSample > thresh) hot = TAPS_PER_PHASE;

            if (hot > 0) {
                --hot;
                const double peak = evaluate4Phases(buf, p);
                if (peak > tpMax) {
                    tpMax = peak;
                    thresh = tpMax * SAFE_INV_L1;
                }
            }
        }
    }

    static inline double evaluate4Phases(const double* buf, int p) {
        const double x0  = buf[p];
        const double x1  = buf[p - 1];
        const double x2  = buf[p - 2];
        const double x3  = buf[p - 3];
        const double x4  = buf[p - 4];
        const double x5  = buf[p - 5];
        const double x6  = buf[p - 6];
        const double x7  = buf[p - 7];
        const double x8  = buf[p - 8];
        const double x9  = buf[p - 9];
        const double x10 = buf[p - 10];
        const double x11 = buf[p - 11];

        const double a0 = std::fabs(
            P0_0 * x0 + P0_1 * x1 + P0_2 * x2 + P0_3 * x3 +
            P0_4 * x4 + P0_5 * x5 + P0_6 * x6 + P0_7 * x7 +
            P0_8 * x8 + P0_9 * x9 + P0_10 * x10 + P0_11 * x11
        );
        const double a1 = std::fabs(
            P1_0 * x0 + P1_1 * x1 + P1_2 * x2 + P1_3 * x3 +
            P1_4 * x4 + P1_5 * x5 + P1_6 * x6 + P1_7 * x7 +
            P1_8 * x8 + P1_9 * x9 + P1_10 * x10 + P1_11 * x11
        );
        const double a2 = std::fabs(
            P1_11 * x0 + P1_10 * x1 + P1_9 * x2 + P1_8 * x3 +
            P1_7 * x4 + P1_6 * x5 + P1_5 * x6 + P1_4 * x7 +
            P1_3 * x8 + P1_2 * x9 + P1_1 * x10 + P1_0 * x11
        );
        const double a3 = std::fabs(
            P0_11 * x0 + P0_10 * x1 + P0_9 * x2 + P0_8 * x3 +
            P0_7 * x4 + P0_6 * x5 + P0_5 * x6 + P0_4 * x7 +
            P0_3 * x8 + P0_2 * x9 + P0_1 * x10 + P0_0 * x11
        );

        return std::max(std::max(a0, a1), std::max(a2, a3));
    }

    int channelCount_;
    std::vector<double> tail_;
    std::vector<double> boundaryScratch_;
    std::vector<int> hotCountdown_;
    std::vector<double> truePeakLin_;
    std::vector<double> samplePeakLin_;
};

/**
 * Native C++17 ITU-R BS.1770 K-weighting + 400 ms sliding-block power + True Peak DSP core.
 *
 * Accepts planar float channels directly from FFmpeg AVFrames (zero interleaving) or
 * converted double tiles, and uses ARM64 NEON `float64x2_t` to execute both stereo
 * channels' K-weighting biquads in lockstep with full IEEE-754 double precision.
 */
class LufsDspCore {
public:
    static constexpr int TILE_FRAMES = 4096;

    LufsDspCore(int sampleRate, int channelCount)
        : sampleRate_(sampleRate),
          channelCount_(channelCount),
          blockSize_(static_cast<int>(0.4 * sampleRate)),
          stepSize_(static_cast<int>(0.1 * sampleRate)),
          invBlockSize_(blockSize_ > 0 ? 1.0 / static_cast<double>(blockSize_) : 0.0),
          useSubBlockAccum_(stepSize_ > 0 && blockSize_ == 4 * stepSize_),
          f1z1_(channelCount, 0.0),
          f1z2_(channelCount, 0.0),
          f2z1_(channelCount, 0.0),
          f2z2_(channelCount, 0.0),
          subBlockRings_(channelCount * 4, 0.0),
          subBlockCompleted_(channelCount, 0),
          curSubSumSq_(channelCount, 0.0),
          curSubCount_(channelCount, 0),
          channelPowers_(channelCount),
          tileBufs_(channelCount * TILE_FRAMES, 0.0),
          truePeak_(channelCount) {
        initKWeightingCoeffs(sampleRate);
        for (int ch = 0; ch < channelCount_; ++ch) {
            channelPowers_[ch].reserve(8192);
        }
        if (!useSubBlockAccum_) {
            fallbackStride_ = blockSize_ + TILE_FRAMES;
            fallbackOverlap_.assign(static_cast<size_t>(channelCount_) * fallbackStride_, 0.0);
            fallbackOverlapLen_.assign(channelCount_, 0);
        }
    }

    /**
     * Hot path for FFmpeg planar 32-bit float (`AV_SAMPLE_FMT_FLTP`, used by AAC, MP3float, Vorbis, Opus).
     * Zero interleaving; uses ARM64 NEON float64x2_t for stereo when available.
     */
    void processPlanarFloats(const float* const* planes, int numFrames) {
        if (numFrames <= 0) return;

#if LUFS_HAS_ARM64_NEON
        if (channelCount_ == 2 && useSubBlockAccum_) {
            processStereoPlanarFloatsNeon(planes[0], planes[1], numFrames);
            return;
        }
#endif
        for (int ch = 0; ch < channelCount_; ++ch) {
            processChannelPlanarFloats(ch, planes[ch], numFrames);
        }
    }

    /**
     * General path for non-FLTP formats after conversion into a per-channel double tile (<= TILE_FRAMES).
     */
    void processChannelTileDoubles(int ch, const double* tile, int tileLen, double tileMaxAbs) {
        if (tileLen <= 0) return;
        truePeak_.processChannel(ch, tile, tileLen, tileMaxAbs);
        if (useSubBlockAccum_) {
            runChannelSubBlocks(ch, tileLen, [tile](int i) { return tile[i]; });
        } else {
            processChannelFallbackFromTile(ch, tile, tileLen);
        }
    }

    /**
     * Stereo path for already-converted double tiles (WAV/FLAC S16/S32/FLT).
     */
    void processStereoTilesDoubles(
        const double* tile0, double maxAbs0,
        const double* tile1, double maxAbs1,
        int tileLen
    ) {
        if (tileLen <= 0) return;
        truePeak_.processChannel(0, tile0, tileLen, maxAbs0);
        truePeak_.processChannel(1, tile1, tileLen, maxAbs1);
#if LUFS_HAS_ARM64_NEON
        if (useSubBlockAccum_) {
            runStereoSubBlocksNeon(tileLen, [tile0, tile1](int i) {
                return float64x2_t{tile0[i], tile1[i]};
            });
            return;
        }
#endif
        if (useSubBlockAccum_) {
            runChannelSubBlocks(0, tileLen, [tile0](int i) { return tile0[i]; });
            runChannelSubBlocks(1, tileLen, [tile1](int i) { return tile1[i]; });
        } else {
            processChannelFallbackFromTile(0, tile0, tileLen);
            processChannelFallbackFromTile(1, tile1, tileLen);
        }
    }

    double* scratchTile(int ch) {
        return tileBufs_.data() + static_cast<size_t>(ch) * TILE_FRAMES;
    }

    int channelCount() const { return channelCount_; }
    size_t blockCount() const { return channelCount_ > 0 ? channelPowers_[0].size() : 0; }
    const std::vector<double>& channelPowers(int ch) const { return channelPowers_[ch]; }
    const std::vector<double>& truePeakLin() const { return truePeak_.truePeakLin(); }
    const std::vector<double>& samplePeakLin() const { return truePeak_.samplePeakLin(); }

private:
    void initKWeightingCoeffs(int fs) {
        constexpr double PI = 3.14159265358979323846;
        const double fsD = static_cast<double>(fs);
        const double f0 = 1681.97445095022;
        const double G = 3.9988776988675;
        const double Q = 0.7071;
        const double K = std::tan(PI * f0 / fsD);
        const double Vh = std::pow(10.0, G / 20.0);
        const double Vb = std::sqrt(Vh);
        const double d = 1.0 + Vb / Q * K + K * K;
        f1b0_ = (Vh + Vb / Q * K + K * K) / d;
        f1b1_ = 2.0 * (K * K - Vh) / d;
        f1b2_ = (Vh - Vb / Q * K + K * K) / d;
        f1a1_ = 2.0 * (K * K - 1.0) / d;
        f1a2_ = (1.0 - Vb / Q * K + K * K) / d;

        const double f0Hp = 38.1354708760226;
        const double kHp = std::tan(PI * f0Hp / fsD);
        const double dHp = 1.0 + kHp / 0.5 + kHp * kHp;
        f2b0_ = 1.0 / dHp;
        f2b1_ = -2.0 / dHp;
        f2b2_ = 1.0 / dHp;
        f2a1_ = 2.0 * (kHp * kHp - 1.0) / dHp;
        f2a2_ = (1.0 - kHp / 0.5 + kHp * kHp) / dHp;
    }

    inline double filterSampleScalar(
        double xn,
        double& z1_1, double& z1_2,
        double& z2_1, double& z2_2
    ) const {
        const double y1 = f1b0_ * xn + z1_1;
        z1_1 = f1b1_ * xn - f1a1_ * y1 + z1_2;
        z1_2 = f1b2_ * xn - f1a2_ * y1;

        const double y2 = f2b0_ * y1 + z2_1;
        z2_1 = f2b1_ * y1 - f2a1_ * y2 + z2_2;
        z2_2 = f2b2_ * y1 - f2a2_ * y2;
        return y2;
    }

#if LUFS_HAS_ARM64_NEON
    template <typename LoadPairFn>
    void runStereoSubBlocksNeon(int count, LoadPairFn&& loadPair) {
        float64x2_t z1_1 = {f1z1_[0], f1z1_[1]};
        float64x2_t z1_2 = {f1z2_[0], f1z2_[1]};
        float64x2_t z2_1 = {f2z1_[0], f2z1_[1]};
        float64x2_t z2_2 = {f2z2_[0], f2z2_[1]};

        const float64x2_t vb1_0 = vdupq_n_f64(f1b0_);
        const float64x2_t vb1_1 = vdupq_n_f64(f1b1_);
        const float64x2_t vb1_2 = vdupq_n_f64(f1b2_);
        const float64x2_t va1_1 = vdupq_n_f64(f1a1_);
        const float64x2_t va1_2 = vdupq_n_f64(f1a2_);

        const float64x2_t vb2_0 = vdupq_n_f64(f2b0_);
        const float64x2_t vb2_1 = vdupq_n_f64(f2b1_);
        const float64x2_t vb2_2 = vdupq_n_f64(f2b2_);
        const float64x2_t va2_1 = vdupq_n_f64(f2a1_);
        const float64x2_t va2_2 = vdupq_n_f64(f2a2_);

        double* ring0 = subBlockRings_.data();
        double* ring1 = subBlockRings_.data() + 4;
        int completed = subBlockCompleted_[0];
        float64x2_t curSum = {curSubSumSq_[0], curSubSumSq_[1]};
        int curCnt = curSubCount_[0];
        const int step = stepSize_;
        const double invBlock = invBlockSize_;
        auto& powers0 = channelPowers_[0];
        auto& powers1 = channelPowers_[1];

        int i = 0;
        while (i < count) {
            const int segLen = std::min(count - i, step - curCnt);
            const int end = i + segLen;
            while (i < end) {
                const float64x2_t xn = loadPair(i);

                const float64x2_t y1 = vfmaq_f64(z1_1, vb1_0, xn);
                z1_1 = vfmsq_f64(vfmaq_f64(z1_2, vb1_1, xn), va1_1, y1);
                z1_2 = vfmsq_f64(vmulq_f64(vb1_2, xn), va1_2, y1);

                const float64x2_t y2 = vfmaq_f64(z2_1, vb2_0, y1);
                z2_1 = vfmsq_f64(vfmaq_f64(z2_2, vb2_1, y1), va2_1, y2);
                z2_2 = vfmsq_f64(vmulq_f64(vb2_2, y1), va2_2, y2);

                curSum = vfmaq_f64(curSum, y2, y2);
                ++i;
            }
            curCnt += segLen;
            if (curCnt == step) {
                const int slot = completed & 3;
                ring0[slot] = vgetq_lane_f64(curSum, 0);
                ring1[slot] = vgetq_lane_f64(curSum, 1);
                ++completed;
                curSum = vdupq_n_f64(0.0);
                curCnt = 0;
                if (completed >= 4) {
                    powers0.push_back((ring0[0] + ring0[1] + ring0[2] + ring0[3]) * invBlock);
                    powers1.push_back((ring1[0] + ring1[1] + ring1[2] + ring1[3]) * invBlock);
                }
            }
        }

        f1z1_[0] = vgetq_lane_f64(z1_1, 0); f1z1_[1] = vgetq_lane_f64(z1_1, 1);
        f1z2_[0] = vgetq_lane_f64(z1_2, 0); f1z2_[1] = vgetq_lane_f64(z1_2, 1);
        f2z1_[0] = vgetq_lane_f64(z2_1, 0); f2z1_[1] = vgetq_lane_f64(z2_1, 1);
        f2z2_[0] = vgetq_lane_f64(z2_2, 0); f2z2_[1] = vgetq_lane_f64(z2_2, 1);
        subBlockCompleted_[0] = completed;
        subBlockCompleted_[1] = completed;
        curSubSumSq_[0] = vgetq_lane_f64(curSum, 0);
        curSubSumSq_[1] = vgetq_lane_f64(curSum, 1);
        curSubCount_[0] = curCnt;
        curSubCount_[1] = curCnt;
    }

    void processStereoPlanarFloatsNeon(const float* src0, const float* src1, int numFrames) {
        double* tile0 = tileBufs_.data();
        double* tile1 = tileBufs_.data() + TILE_FRAMES;

        int frameOffset = 0;
        while (frameOffset < numFrames) {
            const int tileLen = std::min(TILE_FRAMES, numFrames - frameOffset);
            const float* p0 = src0 + frameOffset;
            const float* p1 = src1 + frameOffset;
            float64x2_t vMaxAbs = vdupq_n_f64(0.0);

            runStereoSubBlocksNeon(tileLen, [p0, p1, tile0, tile1, &vMaxAbs](int i) {
                const double d0 = static_cast<double>(p0[i]);
                const double d1 = static_cast<double>(p1[i]);
                tile0[i] = d0;
                tile1[i] = d1;
                const float64x2_t xn = {d0, d1};
                vMaxAbs = vmaxnmq_f64(vMaxAbs, vabsq_f64(xn));
                return xn;
            });

            truePeak_.processChannel(0, tile0, tileLen, vgetq_lane_f64(vMaxAbs, 0));
            truePeak_.processChannel(1, tile1, tileLen, vgetq_lane_f64(vMaxAbs, 1));
            frameOffset += tileLen;
        }
    }
#endif

    template <typename LoadSampleFn>
    void runChannelSubBlocks(int ch, int count, LoadSampleFn&& loadSample) {
        double z1_1 = f1z1_[ch], z1_2 = f1z2_[ch];
        double z2_1 = f2z1_[ch], z2_2 = f2z2_[ch];

        double* ring = subBlockRings_.data() + static_cast<size_t>(ch) * 4;
        int completed = subBlockCompleted_[ch];
        double curSum = curSubSumSq_[ch];
        int curCnt = curSubCount_[ch];
        const int step = stepSize_;
        const double invBlock = invBlockSize_;
        auto& chPowers = channelPowers_[ch];

        int i = 0;
        while (i < count) {
            const int segLen = std::min(count - i, step - curCnt);
            const int end = i + segLen;
            while (i < end) {
                const double y2 = filterSampleScalar(loadSample(i), z1_1, z1_2, z2_1, z2_2);
                curSum += y2 * y2;
                ++i;
            }
            curCnt += segLen;
            if (curCnt == step) {
                ring[completed & 3] = curSum;
                ++completed;
                curSum = 0.0;
                curCnt = 0;
                if (completed >= 4) {
                    chPowers.push_back((ring[0] + ring[1] + ring[2] + ring[3]) * invBlock);
                }
            }
        }

        f1z1_[ch] = z1_1; f1z2_[ch] = z1_2;
        f2z1_[ch] = z2_1; f2z2_[ch] = z2_2;
        subBlockCompleted_[ch] = completed;
        curSubSumSq_[ch] = curSum;
        curSubCount_[ch] = curCnt;
    }

    void processChannelPlanarFloats(int ch, const float* src, int numFrames) {
        double* tile = tileBufs_.data() + static_cast<size_t>(ch) * TILE_FRAMES;
        int frameOffset = 0;
        while (frameOffset < numFrames) {
            const int tileLen = std::min(TILE_FRAMES, numFrames - frameOffset);
            const float* p = src + frameOffset;
            double maxAbs = 0.0;

            if (useSubBlockAccum_) {
                runChannelSubBlocks(ch, tileLen, [p, tile, &maxAbs](int i) {
                    const double xn = static_cast<double>(p[i]);
                    tile[i] = xn;
                    const double a = std::fabs(xn);
                    if (a > maxAbs) maxAbs = a;
                    return xn;
                });
                truePeak_.processChannel(ch, tile, tileLen, maxAbs);
            } else {
                for (int i = 0; i < tileLen; ++i) {
                    const double v = static_cast<double>(p[i]);
                    tile[i] = v;
                    const double a = std::fabs(v);
                    if (a > maxAbs) maxAbs = a;
                }
                truePeak_.processChannel(ch, tile, tileLen, maxAbs);
                processChannelFallbackFromTile(ch, tile, tileLen);
            }
            frameOffset += tileLen;
        }
    }

    void processChannelFallbackFromTile(int ch, const double* tile, int tileLen) {
        double z1_1 = f1z1_[ch], z1_2 = f1z2_[ch];
        double z2_1 = f2z1_[ch], z2_2 = f2z2_[ch];

        double* ov = fallbackOverlap_.data() + static_cast<size_t>(ch) * fallbackStride_;
        const int ovLen = fallbackOverlapLen_[ch];

        for (int i = 0; i < tileLen; ++i) {
            ov[ovLen + i] = filterSampleScalar(tile[i], z1_1, z1_2, z2_1, z2_2);
        }

        f1z1_[ch] = z1_1; f1z2_[ch] = z1_2;
        f2z1_[ch] = z2_1; f2z2_[ch] = z2_2;

        const int totalLen = ovLen + tileLen;
        auto& chPowers = channelPowers_[ch];
        int pos = 0;
        while (pos + blockSize_ <= totalLen) {
            double sumSq = 0.0;
            const int end = pos + blockSize_;
            for (int k = pos; k < end; ++k) {
                const double v = ov[k];
                sumSq += v * v;
            }
            chPowers.push_back(sumSq * invBlockSize_);
            pos += stepSize_;
        }

        const int remaining = totalLen - pos;
        if (remaining > 0 && pos > 0) {
            std::memmove(ov, ov + pos, remaining * sizeof(double));
        }
        fallbackOverlapLen_[ch] = remaining;
    }

    int sampleRate_;
    int channelCount_;
    int blockSize_;
    int stepSize_;
    double invBlockSize_;
    bool useSubBlockAccum_;

    double f1b0_ = 0.0, f1b1_ = 0.0, f1b2_ = 0.0, f1a1_ = 0.0, f1a2_ = 0.0;
    double f2b0_ = 0.0, f2b1_ = 0.0, f2b2_ = 0.0, f2a1_ = 0.0, f2a2_ = 0.0;

    std::vector<double> f1z1_, f1z2_, f2z1_, f2z2_;
    std::vector<double> subBlockRings_;
    std::vector<int> subBlockCompleted_;
    std::vector<double> curSubSumSq_;
    std::vector<int> curSubCount_;

    int fallbackStride_ = 0;
    std::vector<double> fallbackOverlap_;
    std::vector<int> fallbackOverlapLen_;

    std::vector<std::vector<double>> channelPowers_;
    std::vector<double> tileBufs_;
    TruePeakDetector truePeak_;
};

} // namespace lufs
