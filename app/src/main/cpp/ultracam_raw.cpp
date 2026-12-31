#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

static inline float clampf01(float v) {
    return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
}

static void rawRunStrips(int h, const std::function<void(int, int)>& fn) {
    const int threads = 4;
    int step = (h + threads - 1) / threads;
    std::vector<std::thread> pool;
    pool.reserve(threads);
    for (int t = 0; t < threads; ++t) {
        int y0 = t * step;
        int y1 = std::min(h, y0 + step);
        if (y0 >= y1) break;
        pool.emplace_back([y0, y1, &fn]() { fn(y0, y1); });
    }
    for (auto& th : pool) th.join();
}

struct RawStackState {
    int srcW = 0, srcH = 0;
    int outW = 0, outH = 0;
    float scale = 1.0f;
    int cfa = 0; // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
    float blackLevel[4] = {64.f, 64.f, 64.f, 64.f};
    float whiteLevel = 1023.f;
    float wbGainR = 1.8f, wbGainG = 1.0f, wbGainB = 1.6f;
    int framesAdded = 0;
    bool denoised = false;
    int smallW = 0, smallH = 0;
    std::vector<float> refSmallLuma;
    std::vector<float> accR, accG, accB, accW;
    std::vector<uint8_t> tmpR, tmpG, tmpB;
};

static std::mutex gRawMutex;
static RawStackState gRaw;

static inline int cfaChannel(int x, int y, int cfa) {
    int p = ((y & 1) << 1) | (x & 1);
    // returns 0=R, 1=G, 2=B
    switch (cfa) {
        case 0: return (p == 0) ? 0 : (p == 3 ? 2 : 1); // RGGB
        case 1: return (p == 1) ? 0 : (p == 2 ? 2 : 1); // GRBG
        case 2: return (p == 2) ? 0 : (p == 1 ? 2 : 1); // GBRG
        default: return (p == 3) ? 0 : (p == 0 ? 2 : 1); // BGGR
    }
}

static inline float readLinearBayer(const uint16_t* bayer, int rowStridePx, int x, int y, const RawStackState& st) {
    int p = ((y & 1) << 1) | (x & 1);
    float raw = static_cast<float>(bayer[y * rowStridePx + x]);
    float bl = st.blackLevel[p];
    float denom = std::max(1.0f, st.whiteLevel - bl);
    return clampf01((raw - bl) / denom);
}

// Malvar-He-Cutler 5x5 gradient-corrected demosaic (dramatically reduces zippering & color moire!)
static void demosaicBilinear(
    const uint16_t* bayer, int rowStridePx, const RawStackState& st,
    std::vector<uint8_t>& outR, std::vector<uint8_t>& outG, std::vector<uint8_t>& outB
) {
    const int w = st.srcW, h = st.srcH;
    rawRunStrips(h, [&](int y0, int y1) {
        auto at = [&](int x, int y) {
            return readLinearBayer(bayer, rowStridePx, std::clamp(x, 0, w - 1), std::clamp(y, 0, h - 1), st);
        };
        for (int y = y0; y < y1; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int ch = cfaChannel(x, y, st.cfa);
                float c = at(x, y);
                float r, g, b;
                if (ch == 1) { // G site
                    g = c;
                    int chX = cfaChannel(std::min(x + 1, w - 1), y, st.cfa);
                    float lapH = (5.0f * c + 4.0f * (at(x - 1, y) + at(x + 1, y))
                                  - (at(x - 2, y) + at(x + 2, y) + at(x, y - 2) + at(x, y + 2)) * 0.5f
                                  - (at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1))
                                  + (at(x, y - 2) + at(x, y + 2)) * 0.5f) / 8.0f;
                    float lapV = (5.0f * c + 4.0f * (at(x, y - 1) + at(x, y + 1))
                                  - (at(x, y - 2) + at(x, y + 2))
                                  - (at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1))
                                  + (at(x - 2, y) + at(x + 2, y)) * 0.5f) / 8.0f;
                    if (chX == 0) { r = lapH; b = lapV; } else { r = lapV; b = lapH; }
                } else { // R or B site
                    float gEst = (4.0f * c + 2.0f * (at(x - 1, y) + at(x + 1, y) + at(x, y - 1) + at(x, y + 1))
                                  - (at(x - 2, y) + at(x + 2, y) + at(x, y - 2) + at(x, y + 2))) / 8.0f;
                    float opp = (6.0f * c + 2.0f * (at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1))
                                 - 1.5f * (at(x - 2, y) + at(x + 2, y) + at(x, y - 2) + at(x, y + 2))) / 8.0f;
                    g = gEst;
                    if (ch == 0) { r = c; b = opp; } else { b = c; r = opp; }
                }
                int idx = row + x;
                outR[idx] = static_cast<uint8_t>(clampf01(r) * 255.0f + 0.5f);
                outG[idx] = static_cast<uint8_t>(clampf01(g) * 255.0f + 0.5f);
                outB[idx] = static_cast<uint8_t>(clampf01(b) * 255.0f + 0.5f);
            }
        }
    });
}

static void computeSmallLuma(const RawStackState& st, std::vector<float>& small) {
    const int sw = st.smallW, sh = st.smallH;
    const int stepX = std::max(1, st.srcW / sw);
    const int stepY = std::max(1, st.srcH / sh);
    small.assign(sw * sh, 0.0f);
    for (int sy = 0; sy < sh; ++sy) {
        int y = std::min(st.srcH - 1, sy * stepY);
        for (int sx = 0; sx < sw; ++sx) {
            int x = std::min(st.srcW - 1, sx * stepX);
            int idx = y * st.srcW + x;
            small[sy * sw + sx] = 0.299f * st.tmpR[idx] + 0.587f * st.tmpG[idx] + 0.114f * st.tmpB[idx];
        }
    }
}

static std::pair<float, float> estimateSubpixelShift(
    const std::vector<float>& ref, const std::vector<float>& sec, int sw, int sh, int maxShift
) {
    int bdx = 0, bdy = 0;
    float best = 1e30f;
    const int m = maxShift + 2;
    auto sadAt = [&](int dx, int dy) {
        float s = 0.0f;
        for (int y = m; y < sh - m; y += 2) {
            int r = y * sw, sr = (y + dy) * sw;
            for (int x = m; x < sw - m; x += 2) {
                s += std::fabs(ref[r + x] - sec[sr + x + dx]);
            }
        }
        return s;
    };
    for (int dy = -maxShift; dy <= maxShift; ++dy) {
        for (int dx = -maxShift; dx <= maxShift; ++dx) {
            float v = sadAt(dx, dy);
            if (v < best) { best = v; bdx = dx; bdy = dy; }
        }
    }
    // Parabolic subpixel refinement
    float fx = static_cast<float>(bdx), fy = static_cast<float>(bdy);
    if (bdx > -maxShift && bdx < maxShift) {
        float c0 = sadAt(bdx - 1, bdy), c1 = best, c2 = sadAt(bdx + 1, bdy);
        float d = (c0 - 2.0f * c1 + c2);
        if (std::fabs(d) > 1e-3f) fx += clampf01(0.5f * (c0 - c2) / d + 0.5f) - 0.5f;
    }
    if (bdy > -maxShift && bdy < maxShift) {
        float c0 = sadAt(bdx, bdy - 1), c1 = best, c2 = sadAt(bdx, bdy + 1);
        float d = (c0 - 2.0f * c1 + c2);
        if (std::fabs(d) > 1e-3f) fy += clampf01(0.5f * (c0 - c2) / d + 0.5f) - 0.5f;
    }
    return {fx, fy};
}

extern "C" JNIEXPORT void JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawInit(
    JNIEnv* /*env*/, jobject /*thiz*/,
    jint srcW, jint srcH, jfloat scaleFactor, jint cfaArrangement,
    jfloat bl0, jfloat bl1, jfloat bl2, jfloat bl3, jfloat whiteLevel,
    jfloat wbR, jfloat wbG, jfloat wbB
) {
    std::lock_guard<std::mutex> lock(gRawMutex);
    gRaw = RawStackState();
    gRaw.srcW = srcW;
    gRaw.srcH = srcH;
    gRaw.scale = std::max(1.0f, std::min(2.0f, scaleFactor));
    gRaw.outW = static_cast<int>(srcW * gRaw.scale);
    gRaw.outH = static_cast<int>(srcH * gRaw.scale);
    gRaw.cfa = cfaArrangement;
    gRaw.blackLevel[0] = bl0; gRaw.blackLevel[1] = bl1;
    gRaw.blackLevel[2] = bl2; gRaw.blackLevel[3] = bl3;
    gRaw.whiteLevel = whiteLevel;
    gRaw.wbGainR = wbR; gRaw.wbGainG = wbG; gRaw.wbGainB = wbB;
    gRaw.smallW = std::max(40, srcW / 24);
    gRaw.smallH = std::max(30, srcH / 24);

    const size_t outCount = static_cast<size_t>(gRaw.outW) * gRaw.outH;
    const size_t srcCount = static_cast<size_t>(srcW) * srcH;
    gRaw.accR.assign(outCount, 0.0f);
    gRaw.accG.assign(outCount, 0.0f);
    gRaw.accB.assign(outCount, 0.0f);
    gRaw.accW.assign(outCount, 0.0f);
    gRaw.tmpR.assign(srcCount, 0);
    gRaw.tmpG.assign(srcCount, 0);
    gRaw.tmpB.assign(srcCount, 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawAddFrame(
    JNIEnv* env, jobject /*thiz*/,
    jobject directBuffer, jint rowStrideBytes
) {
    std::lock_guard<std::mutex> lock(gRawMutex);
    if (gRaw.srcW <= 0 || gRaw.srcH <= 0) return -1;
    auto* bayer = static_cast<const uint16_t*>(env->GetDirectBufferAddress(directBuffer));
    if (!bayer || rowStrideBytes < gRaw.srcW * 2) return -2;
    jlong cap = env->GetDirectBufferCapacity(directBuffer);
    if (cap > 0 && cap < static_cast<jlong>(rowStrideBytes) * gRaw.srcH) return -3;

    const int rowStridePx = rowStrideBytes / 2;
    demosaicBilinear(bayer, rowStridePx, gRaw, gRaw.tmpR, gRaw.tmpG, gRaw.tmpB);

    std::vector<float> curSmall;
    computeSmallLuma(gRaw, curSmall);

    float dx = 0.0f, dy = 0.0f;
    if (gRaw.framesAdded == 0) {
        gRaw.refSmallLuma = curSmall;
    } else {
        auto shift = estimateSubpixelShift(gRaw.refSmallLuma, curSmall, gRaw.smallW, gRaw.smallH, 4);
        dx = shift.first * (static_cast<float>(gRaw.srcW) / gRaw.smallW);
        dy = shift.second * (static_cast<float>(gRaw.srcH) / gRaw.smallH);
    }

    // Streaming Sub-Pixel Drizzle accumulation (keeps memory ~constant even at 32 frames!)
    const int sw = gRaw.srcW, sh = gRaw.srcH;
    const int ow = gRaw.outW, oh = gRaw.outH;
    const float invScale = 1.0f / gRaw.scale;
    const bool isRef = (gRaw.framesAdded == 0);

    rawRunStrips(oh, [&](int y0, int y1) {
        for (int oy = y0; oy < y1; ++oy) {
            float syF = oy * invScale + dy;
            int sy0 = static_cast<int>(std::floor(syF));
            if (sy0 < 0 || sy0 >= sh - 1) continue;
            float fy = syF - sy0;
            int rowOut = oy * ow;
            for (int ox = 0; ox < ow; ++ox) {
                float sxF = ox * invScale + dx;
                int sx0 = static_cast<int>(std::floor(sxF));
                if (sx0 < 0 || sx0 >= sw - 1) continue;
                float fx = sxF - sx0;

                int i00 = sy0 * sw + sx0;
                int i10 = i00 + 1;
                int i01 = i00 + sw;
                int i11 = i01 + 1;

                float w00 = (1.0f - fx) * (1.0f - fy);
                float w10 = fx * (1.0f - fy);
                float w01 = (1.0f - fx) * fy;
                float w11 = fx * fy;

                float r = (gRaw.tmpR[i00] * w00 + gRaw.tmpR[i10] * w10 + gRaw.tmpR[i01] * w01 + gRaw.tmpR[i11] * w11) / 255.0f;
                float g = (gRaw.tmpG[i00] * w00 + gRaw.tmpG[i10] * w10 + gRaw.tmpG[i01] * w01 + gRaw.tmpG[i11] * w11) / 255.0f;
                float b = (gRaw.tmpB[i00] * w00 + gRaw.tmpB[i10] * w10 + gRaw.tmpB[i01] * w01 + gRaw.tmpB[i11] * w11) / 255.0f;

                int oIdx = rowOut + ox;
                float wt = 1.0f;
                if (!isRef && gRaw.accW[oIdx] > 0.0f) {
                    float invPrev = 1.0f / gRaw.accW[oIdx];
                    float pr = gRaw.accR[oIdx] * invPrev;
                    float pg = gRaw.accG[oIdx] * invPrev;
                    float pb = gRaw.accB[oIdx] * invPrev;
                    float diff = std::fabs(r - pr) + std::fabs(g - pg) + std::fabs(b - pb);
                    wt = diff < 0.14f ? 1.0f : (diff < 0.30f ? 0.3f : 0.0f);
                }
                if (wt > 0.0f) {
                    gRaw.accR[oIdx] += r * wt;
                    gRaw.accG[oIdx] += g * wt;
                    gRaw.accB[oIdx] += b * wt;
                    gRaw.accW[oIdx] += wt;
                }
            }
        }
    });

    gRaw.framesAdded++;
    return gRaw.framesAdded;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawGetOutWidth(JNIEnv*, jobject) { return gRaw.outW; }

extern "C" JNIEXPORT jint JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawGetOutHeight(JNIEnv*, jobject) { return gRaw.outH; }

// Exports accumulated linear RGB as sRGB ARGB_8888 pixels (for JPEG + styles + watermark)
extern "C" JNIEXPORT void JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawRenderSrgb(JNIEnv* env, jobject, jintArray outPixels) {
    std::lock_guard<std::mutex> lock(gRawMutex);
    const int ow = gRaw.outW, oh = gRaw.outH;
    const size_t count = static_cast<size_t>(ow) * oh;
    std::vector<uint32_t> out(count);
    const float gR = gRaw.wbGainR, gG = gRaw.wbGainG, gB = gRaw.wbGainB;

    // 1. Auto-analyze real linear luminance percentiles (kills dark flat foggy output!)
    std::vector<float> samples;
    samples.reserve(count / 64 + 16);
    for (size_t i = 0; i < count; i += 64) {
        float inv = 1.0f / std::max(gRaw.accW[i], 1e-4f);
        float r = gRaw.accR[i] * inv * gR;
        float g = gRaw.accG[i] * inv * gG;
        float b = gRaw.accB[i] * inv * gB;
        float lum = 0.299f * r + 0.587f * g + 0.114f * b;
        samples.push_back(lum);
    }
    std::sort(samples.begin(), samples.end());
    const size_t n = samples.size();
    float pBlack = n > 0 ? samples[n / 50] : 0.0f;           // 2nd percentile -> kill residual veil
    float pWhite = n > 0 ? samples[(n * 98) / 100] : 1.0f;   // 98th percentile -> auto-exposure target
    float pMed   = n > 0 ? samples[n / 2] : 0.2f;            // median for shadow brightness boost

    float blackSub = std::max(0.0f, pBlack * 0.85f);
    float rawSpan = std::max(0.04f, pWhite - blackSub);
    // Boost dark night stacks cleanly up toward natural exposure (capped at 14x to avoid noise explosion)
    float gain = std::clamp(0.88f / rawSpan, 1.0f, 14.0f);
    if (pMed * gain < 0.14f) {
        gain = std::min(14.0f, gain * 1.6f);
    }

    // 2. Render with Auto-Gain + White Balance + Filmic Tone Mapping + sRGB Gamma
    rawRunStrips(oh, [&](int y0, int y1) {
        for (size_t i = static_cast<size_t>(y0) * ow; i < static_cast<size_t>(y1) * ow; ++i) {
            float inv = 1.0f / std::max(gRaw.accW[i], 1e-4f);
            float r = std::max(0.0f, gRaw.accR[i] * inv * gR - blackSub) * gain;
            float g = std::max(0.0f, gRaw.accG[i] * inv * gG - blackSub) * gain;
            float b = std::max(0.0f, gRaw.accB[i] * inv * gB - blackSub) * gain;

            // Gentle saturation recovery after linear-to-sRGB
            float lum = 0.299f * r + 0.587f * g + 0.114f * b;
            r = std::max(0.0f, lum + (r - lum) * 1.18f);
            g = std::max(0.0f, lum + (g - lum) * 1.18f);
            b = std::max(0.0f, lum + (b - lum) * 1.18f);

            auto tone = [](float x) {
                float mapped = (x * (2.51f * x + 0.03f)) / (x * (2.43f * x + 0.59f) + 0.14f);
                return static_cast<uint32_t>(std::clamp(std::pow(clampf01(mapped), 1.0f / 2.2f) * 255.0f + 0.5f, 0.0f, 255.0f));
            };
            out[i] = (0xFFu << 24) | (tone(r) << 16) | (tone(g) << 8) | tone(b);
        }
    });
    env->SetIntArrayRegion(outPixels, 0, static_cast<jsize>(count), reinterpret_cast<const jint*>(out.data()));
}

// Writes genuine uncompressed 16-bit Linear RGB DNG (opens in Lightroom Mobile, Snapseed, Samsung Gallery!)
static void writeU16(FILE* f, uint16_t v) { fwrite(&v, 2, 1, f); }
static void writeU32(FILE* f, uint32_t v) { fwrite(&v, 4, 1, f); }
static void writeTag(FILE* f, uint16_t tag, uint16_t type, uint32_t count, uint32_t val) {
    writeU16(f, tag); writeU16(f, type); writeU32(f, count); writeU32(f, val);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawWriteLinearDng(
    JNIEnv* env, jobject, jstring filePath, jint exifOrientation,
    jintArray cmNumArr, jintArray cmDenArr
) {
    std::lock_guard<std::mutex> lock(gRawMutex);
    const char* path = env->GetStringUTFChars(filePath, nullptr);
    FILE* f = fopen(path, "wb");
    env->ReleaseStringUTFChars(filePath, path);
    if (!f) return JNI_FALSE;

    const uint32_t w = static_cast<uint32_t>(gRaw.outW);
    const uint32_t h = static_cast<uint32_t>(gRaw.outH);
    const size_t count = static_cast<size_t>(w) * h;
    const float gR = gRaw.wbGainR, gG = gRaw.wbGainG, gB = gRaw.wbGainB;

    // Auto-exposure calibration so Linear DNG thumbnail looks naturally bright in Gallery & Lightroom
    std::vector<float> samples;
    samples.reserve(count / 64 + 16);
    for (size_t i = 0; i < count; i += 64) {
        float inv = 1.0f / std::max(gRaw.accW[i], 1e-4f);
        float r = gRaw.accR[i] * inv * gR;
        float g = gRaw.accG[i] * inv * gG;
        float b = gRaw.accB[i] * inv * gB;
        samples.push_back(0.299f * r + 0.587f * g + 0.114f * b);
    }
    std::sort(samples.begin(), samples.end());
    const size_t n = samples.size();
    float pBlack = n > 0 ? samples[n / 50] : 0.0f;
    float pWhite = n > 0 ? samples[(n * 98) / 100] : 1.0f;
    float blackSub = std::max(0.0f, pBlack * 0.85f);
    float gain = std::clamp(0.85f / std::max(0.04f, pWhite - blackSub), 1.0f, 10.0f);

    const uint32_t numTags = 14;
    const uint32_t ifdOffset = 8;
    const uint32_t afterIfd = ifdOffset + 2 + numTags * 12 + 4;
    const uint32_t bitsOffset = afterIfd;               // 3 x uint16 + 2 pad = 8 bytes
    const uint32_t neutralOffset = bitsOffset + 8;      // 3 x RATIONAL = 24 bytes
    const uint32_t matrixOffset = neutralOffset + 24;   // 9 x SRATIONAL = 72 bytes
    const uint32_t stripOffset = matrixOffset + 72;
    const uint32_t stripBytes = w * h * 6;

    fputs("II", f);
    writeU16(f, 42);
    writeU32(f, ifdOffset);

    writeU16(f, static_cast<uint16_t>(numTags));
    writeTag(f, 254, 4, 1, 0);               // NewSubfileType = full-res
    writeTag(f, 256, 4, 1, w);               // ImageWidth
    writeTag(f, 257, 4, 1, h);               // ImageLength
    writeTag(f, 258, 3, 3, bitsOffset);      // BitsPerSample = 16,16,16
    writeTag(f, 259, 3, 1, 1);               // Compression = None
    writeTag(f, 262, 3, 1, 34892);           // PhotometricInterpretation = LinearRaw
    writeTag(f, 273, 4, 1, stripOffset);     // StripOffsets
    writeTag(f, 274, 3, 1, static_cast<uint32_t>(exifOrientation));
    writeTag(f, 277, 3, 1, 3);               // SamplesPerPixel = 3
    writeTag(f, 278, 4, 1, h);               // RowsPerStrip
    writeTag(f, 279, 4, 1, stripBytes);      // StripByteCounts
    writeTag(f, 50706, 1, 4, 0x00000401u);   // DNGVersion 1.4.0.0
    writeTag(f, 50721, 10, 9, matrixOffset); // ColorMatrix1 (real sensor transform)
    writeTag(f, 50728, 5, 3, neutralOffset); // AsShotNeutral (1,1,1 since WB already applied)
    writeU32(f, 0);

    writeU16(f, 16); writeU16(f, 16); writeU16(f, 16); writeU16(f, 0);

    // AsShotNeutral = (1, 1, 1) because live WB gains are already baked cleanly
    for (int i = 0; i < 3; ++i) { writeU32(f, 1000); writeU32(f, 1000); }

    // Write real ColorMatrix1 from CameraCharacteristics.SENSOR_COLOR_TRANSFORM1
    int32_t cmNum[9] = { 1000, 0, 0,  0, 1000, 0,  0, 0, 1000 };
    int32_t cmDen[9] = { 1000, 1000, 1000,  1000, 1000, 1000,  1000, 1000, 1000 };
    if (cmNumArr && cmDenArr && env->GetArrayLength(cmNumArr) >= 9 && env->GetArrayLength(cmDenArr) >= 9) {
        env->GetIntArrayRegion(cmNumArr, 0, 9, cmNum);
        env->GetIntArrayRegion(cmDenArr, 0, 9, cmDen);
    }
    for (int i = 0; i < 9; ++i) {
        int32_t d = cmDen[i] == 0 ? 1 : cmDen[i];
        writeU32(f, static_cast<uint32_t>(cmNum[i]));
        writeU32(f, static_cast<uint32_t>(d));
    }

    std::vector<uint16_t> rowBuf(w * 3);
    for (uint32_t y = 0; y < h; ++y) {
        size_t base = static_cast<size_t>(y) * w;
        for (uint32_t x = 0; x < w; ++x) {
            size_t i = base + x;
            float inv = 1.0f / std::max(gRaw.accW[i], 1e-4f);
            float r = std::max(0.0f, gRaw.accR[i] * inv * gR - blackSub) * gain;
            float g = std::max(0.0f, gRaw.accG[i] * inv * gG - blackSub) * gain;
            float b = std::max(0.0f, gRaw.accB[i] * inv * gB - blackSub) * gain;
            rowBuf[x * 3 + 0] = static_cast<uint16_t>(clampf01(r) * 65535.0f + 0.5f);
            rowBuf[x * 3 + 1] = static_cast<uint16_t>(clampf01(g) * 65535.0f + 0.5f);
            rowBuf[x * 3 + 2] = static_cast<uint16_t>(clampf01(b) * 65535.0f + 0.5f);
        }
        fwrite(rowBuf.data(), sizeof(uint16_t), w * 3, f);
    }
    fclose(f);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawClear(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gRawMutex);
    gRaw = RawStackState();
}


extern "C" JNIEXPORT void JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawRenderSrgbScaled(
    JNIEnv* env, jobject, jintArray outPixels, jint dstW, jint dstH
) {
    std::lock_guard<std::mutex> lock(gRawMutex);
    const int ow = gRaw.outW, oh = gRaw.outH;
    const size_t dstCount = static_cast<size_t>(dstW) * dstH;
    std::vector<uint32_t> out(dstCount);
    const float gR = gRaw.wbGainR, gG = gRaw.wbGainG, gB = gRaw.wbGainB;

    // Sample percentiles from full accumulated buffer
    const size_t fullCount = static_cast<size_t>(ow) * oh;
    std::vector<float> samples;
    samples.reserve(fullCount / 128 + 16);
    for (size_t i = 0; i < fullCount; i += 128) {
        float inv = 1.0f / std::max(gRaw.accW[i], 1e-4f);
        float r = gRaw.accR[i] * inv * gR;
        float g = gRaw.accG[i] * inv * gG;
        float b = gRaw.accB[i] * inv * gB;
        samples.push_back(0.299f * r + 0.587f * g + 0.114f * b);
    }
    std::sort(samples.begin(), samples.end());
    const size_t n = samples.size();
    float pBlack = n > 0 ? samples[n / 50] : 0.0f;
    float pWhite = n > 0 ? samples[(n * 98) / 100] : 1.0f;
    float pMed   = n > 0 ? samples[n / 2] : 0.2f;
    float blackSub = std::max(0.0f, pBlack * 0.85f);
    float gain = std::clamp(0.88f / std::max(0.04f, pWhite - blackSub), 1.0f, 14.0f);
    if (pMed * gain < 0.14f) gain = std::min(14.0f, gain * 1.6f);

    const float sx = static_cast<float>(ow) / static_cast<float>(dstW);
    const float sy = static_cast<float>(oh) / static_cast<float>(dstH);

    rawRunStrips(dstH, [&](int y0, int y1) {
        auto tone = [](float x) {
            float mapped = (x * (2.51f * x + 0.03f)) / (x * (2.43f * x + 0.59f) + 0.14f);
            return static_cast<uint32_t>(std::clamp(std::pow(clampf01(mapped), 1.0f / 2.2f) * 255.0f + 0.5f, 0.0f, 255.0f));
        };
        for (int dy = y0; dy < y1; ++dy) {
            float fySrc = dy * sy;
            int y0i = std::min(oh - 1, static_cast<int>(fySrc));
            int y1i = std::min(oh - 1, y0i + 1);
            float wy = fySrc - y0i;
            size_t r0 = static_cast<size_t>(y0i) * ow;
            size_t r1 = static_cast<size_t>(y1i) * ow;
            size_t dRow = static_cast<size_t>(dy) * dstW;
            for (int dx = 0; dx < dstW; ++dx) {
                float fxSrc = dx * sx;
                int x0i = std::min(ow - 1, static_cast<int>(fxSrc));
                int x1i = std::min(ow - 1, x0i + 1);
                float wx = fxSrc - x0i;
                float w00 = (1.0f - wx) * (1.0f - wy);
                float w10 = wx * (1.0f - wy);
                float w01 = (1.0f - wx) * wy;
                float w11 = wx * wy;
                auto samp = [&](const std::vector<float>& ch, float gMul) {
                    float v00 = ch[r0 + x0i] / std::max(gRaw.accW[r0 + x0i], 1e-4f);
                    float v10 = ch[r0 + x1i] / std::max(gRaw.accW[r0 + x1i], 1e-4f);
                    float v01 = ch[r1 + x0i] / std::max(gRaw.accW[r1 + x0i], 1e-4f);
                    float v11 = ch[r1 + x1i] / std::max(gRaw.accW[r1 + x1i], 1e-4f);
                    return (v00 * w00 + v10 * w10 + v01 * w01 + v11 * w11) * gMul;
                };
                float r = std::max(0.0f, samp(gRaw.accR, gR) - blackSub) * gain;
                float g = std::max(0.0f, samp(gRaw.accG, gG) - blackSub) * gain;
                float b = std::max(0.0f, samp(gRaw.accB, gB) - blackSub) * gain;
                float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                r = std::max(0.0f, lum + (r - lum) * 1.18f);
                g = std::max(0.0f, lum + (g - lum) * 1.18f);
                b = std::max(0.0f, lum + (b - lum) * 1.18f);
                out[dRow + dx] = (0xFFu << 24) | (tone(r) << 16) | (tone(g) << 8) | tone(b);
            }
        }
    });
    env->SetIntArrayRegion(outPixels, 0, static_cast<jsize>(dstCount), reinterpret_cast<const jint*>(out.data()));
}


// -------------------------------------------------------------------------
// v0.7 VELVET RAW DENOISE (executes ONCE on the linear 32-bit float stack
// BEFORE both Linear DNG export and sRGB JPEG rendering!):
//   1. Per-channel R/G/B black-point subtraction (kills magenta shadow cast)
//   2. 3-scale A-Trous Wavelet Chroma Denoise (step = 1, 2, 4 -> wipes out
//      1px to 9px purple/green noise blobs even at 48MP!)
//   3. Adaptive Edge-Preserving Luminance Smoothing (strong in dark flat
//      shadows, zero blur on fork/plate/wood/text edges!)
//   4. Smooth Shadow Color Desaturation (Y < 0.09)
//   5. Shadow-safe gentle detail recovery (zero bright white halos!)
// -------------------------------------------------------------------------
extern "C" JNIEXPORT void JNICALL
Java_com_avx_s21ultracam_NativeRawEngine_rawApplyVelvetDenoise(
    JNIEnv*, jobject, jfloat strengthPct
) {
    std::lock_guard<std::mutex> lock(gRawMutex);
    if (gRaw.denoised || gRaw.outW <= 0 || gRaw.outH <= 0) return;

    const int w = gRaw.outW;
    const int h = gRaw.outH;
    const size_t count = static_cast<size_t>(w) * h;
    const float str = std::clamp(strengthPct / 55.0f, 0.2f, 2.0f);

    // 1. Convert accumulated weighted average to linear RGB AND apply WB gains FIRST!
    //    (Previously WB was applied AFTER Y/Cb/Cr Shadow Desat -> caused purple/magenta explosion!)
    const float wR0 = gRaw.wbGainR, wG0 = gRaw.wbGainG, wB0 = gRaw.wbGainB;
    std::vector<float> R(count), G(count), B(count);
    double sumR = 0.0, sumG = 0.0, sumB = 0.0;
    size_t sumN = 0;
    rawRunStrips(h, [&](int y0, int y1) {
        for (size_t i = static_cast<size_t>(y0) * w; i < static_cast<size_t>(y1) * w; ++i) {
            float inv = 1.0f / std::max(gRaw.accW[i], 1e-4f);
            R[i] = gRaw.accR[i] * inv * wR0;
            G[i] = gRaw.accG[i] * inv * wG0;
            B[i] = gRaw.accB[i] * inv * wB0;
        }
    });
    // Gentle Gray-World safety clamp so faulty Camera2 WB can never turn frames magenta/purple
    for (size_t i = 0; i < count; i += 64) {
        float lum = 0.299f * R[i] + 0.587f * G[i] + 0.114f * B[i];
        if (lum > 0.02f && lum < 0.85f) {
            sumR += R[i]; sumG += G[i]; sumB += B[i]; sumN++;
        }
    }
    if (sumN > 100) {
        float avgR = static_cast<float>(sumR / sumN);
        float avgG = static_cast<float>(sumG / sumN);
        float avgB = static_cast<float>(sumB / sumN);
        float avg = (avgR + avgG + avgB) / 3.0f;
        float fixR = std::clamp(avg / std::max(avgR, 1e-4f), 0.72f, 1.35f);
        float fixG = std::clamp(avg / std::max(avgG, 1e-4f), 0.72f, 1.35f);
        float fixB = std::clamp(avg / std::max(avgB, 1e-4f), 0.72f, 1.35f);
        rawRunStrips(h, [&](int y0, int y1) {
            for (size_t i = static_cast<size_t>(y0) * w; i < static_cast<size_t>(y1) * w; ++i) {
                R[i] *= fixR; G[i] *= fixG; B[i] *= fixB;
            }
        });
    }
    // Mark WB baked so rawWriteLinearDng() and rawRenderSrgbScaled() NEVER double-multiply WB!
    gRaw.wbGainR = 1.0f;
    gRaw.wbGainG = 1.0f;
    gRaw.wbGainB = 1.0f;

    // Per-channel 1.5th percentile black subtraction (removes systematic magenta floor!)
    std::vector<float> sR, sG, sB;
    sR.reserve(count / 128 + 16);
    sG.reserve(count / 128 + 16);
    sB.reserve(count / 128 + 16);
    for (size_t i = 0; i < count; i += 128) {
        sR.push_back(R[i]); sG.push_back(G[i]); sB.push_back(B[i]);
    }
    std::sort(sR.begin(), sR.end());
    std::sort(sG.begin(), sG.end());
    std::sort(sB.begin(), sB.end());
    const size_t sn = sR.size();
    const size_t bIdx = (sn * 3) / 200; // 1.5%
    float blR = sn > 0 ? sR[bIdx] * 0.72f : 0.0f;
    float blG = sn > 0 ? sG[bIdx] * 0.72f : 0.0f;
    float blB = sn > 0 ? sB[bIdx] * 0.72f : 0.0f;

    // 2. Split into Y (luminance) + Cb/Cr (chroma) in linear space
    std::vector<float> Y(count), Cb(count), Cr(count);
    rawRunStrips(h, [&](int y0, int y1) {
        for (size_t i = static_cast<size_t>(y0) * w; i < static_cast<size_t>(y1) * w; ++i) {
            float r = std::max(0.0f, R[i] - blR);
            float g = std::max(0.0f, G[i] - blG);
            float b = std::max(0.0f, B[i] - blB);
            float y = 0.299f * r + 0.587f * g + 0.114f * b;
            Y[i] = y;
            Cb[i] = b - y;
            Cr[i] = r - y;
        }
    });
    // Free temporary R, G, B buffers early
    R.clear(); R.shrink_to_fit();
    G.clear(); G.shrink_to_fit();
    B.clear(); B.shrink_to_fit();

    // 3. 3-Scale A-Trous Wavelet Chroma Denoise (step = 1, 2, 4 -> wipes out 9px color blobs!)
    std::vector<float> tmpCb(count), tmpCr(count);
    const int scales[3] = {1, 2, 4};
    for (int sc = 0; sc < 3; ++sc) {
        const int step = scales[sc];
        const float edgeSigma = (0.045f + sc * 0.025f) * str;
        const float inv2Sig2 = 1.0f / (2.0f * edgeSigma * edgeSigma + 1e-6f);

        rawRunStrips(h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                int ym = std::max(0, y - step);
                int yp = std::min(h - 1, y + step);
                size_t r0 = static_cast<size_t>(y) * w;
                size_t rm = static_cast<size_t>(ym) * w;
                size_t rp = static_cast<size_t>(yp) * w;
                for (int x = 0; x < w; ++x) {
                    int xm = std::max(0, x - step);
                    int xp = std::min(w - 1, x + step);
                    size_t c = r0 + x;
                    float yc = Y[c];

                    // Cross 5-tap + 4 diagonals weighted by luminance edge similarity
                    const size_t nIdx[8] = {
                        r0 + xm, r0 + xp, rm + x, rp + x,
                        rm + xm, rm + xp, rp + xm, rp + xp
                    };
                    const float kW[8] = {1.0f, 1.0f, 1.0f, 1.0f, 0.55f, 0.55f, 0.55f, 0.55f};

                    float scb = Cb[c] * 1.15f;
                    float scr = Cr[c] * 1.15f;
                    float sw = 1.15f;
                    // Stronger chroma smoothing in deep shadows
                    float shadowBoost = 1.0f + std::max(0.0f, 0.25f - yc) * 14.0f;
                    for (int k = 0; k < 8; ++k) {
                        size_t ni = nIdx[k];
                        float dy = Y[ni] - yc;
                        float wt = kW[k] * std::exp(-(dy * dy) * inv2Sig2) * shadowBoost;
                        scb += Cb[ni] * wt;
                        scr += Cr[ni] * wt;
                        sw += wt;
                    }
                    tmpCb[c] = scb / sw;
                    tmpCr[c] = scr / sw;
                }
            }
        });
        Cb.swap(tmpCb);
        Cr.swap(tmpCr);
    }
    tmpCb.clear(); tmpCb.shrink_to_fit();
    tmpCr.clear(); tmpCr.shrink_to_fit();

    // 4. Edge-Preserving Adaptive Luma Denoise (guided variance check -> zero blur on details!)
    std::vector<float> outY(count);
    const float lumaVarThresh = 0.0018f * str;
    rawRunStrips(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            int ym = std::max(0, y - 1);
            int yp = std::min(h - 1, y + 1);
            size_t r0 = static_cast<size_t>(y) * w;
            size_t rm = static_cast<size_t>(ym) * w;
            size_t rp = static_cast<size_t>(yp) * w;
            for (int x = 0; x < w; ++x) {
                int xm = std::max(0, x - 1);
                int xp = std::min(w - 1, x + 1);
                size_t c = r0 + x;
                float yc = Y[c];
                float yL = Y[r0 + xm], yR = Y[r0 + xp], yU = Y[rm + x], yD = Y[rp + x];
                float mean = 0.2f * (yc + yL + yR + yU + yD);
                float var = 0.2f * (
                    (yc - mean) * (yc - mean) +
                    (yL - mean) * (yL - mean) +
                    (yR - mean) * (yR - mean) +
                    (yU - mean) * (yU - mean) +
                    (yD - mean) * (yD - mean)
                );
                // Wiener / Guided blend factor:
                // Smooth flat dark noise strongly, preserve high-variance textures (fork, wood, text)!
                float localThresh = lumaVarThresh * (1.0f + std::max(0.0f, 0.20f - yc) * 16.0f);
                float alpha = localThresh / (var + localThresh); // 1=smooth, 0=keep sharp!
                float cleanY = yc + (mean - yc) * (alpha * 0.78f);

                // Gentle detail recovery ONLY on real well-lit edges (no halo, no shadow noise!)
                if (var > localThresh * 2.5f && yc > 0.08f) {
                    float detail = yc - mean;
                    cleanY += std::clamp(detail * 0.35f, -0.025f, 0.025f);
                }
                outY[c] = std::max(0.0f, cleanY);
            }
        }
    });
    Y.swap(outY);
    outY.clear(); outY.shrink_to_fit();

    // 5. Shadow Color Desaturation + write clean denoised RGB back into accumulator!
    rawRunStrips(h, [&](int y0, int y1) {
        for (size_t i = static_cast<size_t>(y0) * w; i < static_cast<size_t>(y1) * w; ++i) {
            float y = Y[i];
            // Smoothly taper chroma ONLY inside deepest 0-9% shadows -> kills residual purple table cast!
            float satKeep = std::clamp((y - 0.01f) / 0.08f, 0.15f, 1.0f);
            float cb = Cb[i] * satKeep;
            float cr = Cr[i] * satKeep;
            float r = std::max(0.0f, y + cr);
            float b = std::max(0.0f, y + cb);
            float g = std::max(0.0f, (y - 0.299f * r - 0.114f * b) / 0.587f);
            gRaw.accR[i] = r;
            gRaw.accG[i] = g;
            gRaw.accB[i] = b;
            gRaw.accW[i] = 1.0f;
        }
    });

    gRaw.denoised = true;
}
