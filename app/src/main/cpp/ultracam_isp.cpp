#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <functional>
#include <thread>
#include <vector>

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static inline uint8_t clampU8(float v) {
    int i = static_cast<int>(v + 0.5f);
    return static_cast<uint8_t>(i < 0 ? 0 : (i > 255 ? 255 : i));
}

static inline float lumaOf(uint32_t argb) {
    float r = static_cast<float>((argb >> 16) & 0xFF);
    float g = static_cast<float>((argb >> 8) & 0xFF);
    float b = static_cast<float>(argb & 0xFF);
    return 0.299f * r + 0.587f * g + 0.114f * b;
}

static inline float sCurve(float x, float strength) {
    float c = (x - 0.5f) * strength;
    return clampf(0.5f + c / (1.0f + std::fabs(c) * 0.65f), 0.0f, 1.0f);
}

static void runStrips(int h, const std::function<void(int, int)>& fn) {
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

// Compute Mertens Exposure Fusion quality weight per pixel:
// well-exposedness * (contrast + eps) * (saturation + eps)
static inline float mertensWeight(uint32_t c, uint32_t l, uint32_t r, uint32_t u, uint32_t d) {
    float cr = ((c >> 16) & 0xFF) / 255.0f;
    float cg = ((c >> 8) & 0xFF) / 255.0f;
    float cb = (c & 0xFF) / 255.0f;

    // 1. Well-exposedness Gaussian around 0.5 (sigma = 0.22)
    auto gW = [](float v) {
        float diff = v - 0.5f;
        return std::exp(-(diff * diff) / (2.0f * 0.22f * 0.22f));
    };
    float expo = gW(cr) * gW(cg) * gW(cb);

    // 2. Local contrast (Laplacian)
    float yc = 0.299f * cr + 0.587f * cg + 0.114f * cb;
    float lap = std::fabs(4.0f * yc - (lumaOf(l) + lumaOf(r) + lumaOf(u) + lumaOf(d)) / 255.0f);
    float contrast = std::pow(lap + 0.02f, 0.7f);

    // 3. Saturation
    float mean = (cr + cg + cb) / 3.0f;
    float sat = std::sqrt(((cr - mean) * (cr - mean) + (cg - mean) * (cg - mean) + (cb - mean) * (cb - mean)) / 3.0f);

    return expo * contrast * (sat + 0.08f) + 1e-4f;
}

extern "C" JNIEXPORT void JNICALL
Java_com_avx_s21ultracam_NativeIsp_processMultiFrame(
    JNIEnv* env,
    jobject /*thiz*/,
    jintArray outPixels,
    jobjectArray frameArrays,
    jint w,
    jint h,
    jint styleOrdinal,
    jboolean adaptiveHdr,
    jboolean nightMode,
    jboolean dehazeOn,
    jboolean smartDenoise,
    jboolean halationOn,
    jfloat focusDiopters,
    jint warmth,
    jint contrastPct,
    jint satPct,
    jint dehazePct,
    jint denoisePct,
    jint sharpenPct,
    jint vignettePct,
    jint grainPct,
    jfloat lensChromaNr,
    jfloat lensLumaNr,
    jfloat lensDehaze,
    jfloat lensSharpen
) {
    const int count = w * h;
    const int numFrames = env->GetArrayLength(frameArrays);
    if (numFrames <= 0) return;

    // Fetch raw pointers for all frames
    std::vector<jintArray> jArrs(numFrames);
    std::vector<jint*> ptrs(numFrames);
    for (int i = 0; i < numFrames; ++i) {
        jArrs[i] = static_cast<jintArray>(env->GetObjectArrayElement(frameArrays, i));
        ptrs[i] = env->GetIntArrayElements(jArrs[i], nullptr);
    }

    std::vector<uint32_t> work(count);

    // -------------------------------------------------------------
    // STEP 1: Tile-aligned (6x6 grid) Mertens Exposure Fusion HDR!
    // -------------------------------------------------------------
    if (numFrames == 1) {
        for (int i = 0; i < count; ++i) work[i] = static_cast<uint32_t>(ptrs[0][i]);
    } else {
        const uint32_t* ref = reinterpret_cast<const uint32_t*>(ptrs[0]);
        std::vector<float> accR(count, 0.0f);
        std::vector<float> accG(count, 0.0f);
        std::vector<float> accB(count, 0.0f);
        std::vector<float> accW(count, 0.0f);

        // Add reference frame first
        runStrips(h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                int r = y * w;
                int ym = std::max(0, y - 1) * w;
                int yp = std::min(h - 1, y + 1) * w;
                for (int x = 0; x < w; ++x) {
                    int idx = r + x;
                    uint32_t c = ref[idx];
                    float wt = adaptiveHdr
                        ? mertensWeight(c, ref[r + std::max(0, x - 1)], ref[r + std::min(w - 1, x + 1)], ref[ym + x], ref[yp + x])
                        : 1.0f;
                    accR[idx] = ((c >> 16) & 0xFF) * wt;
                    accG[idx] = ((c >> 8) & 0xFF) * wt;
                    accB[idx] = (c & 0xFF) * wt;
                    accW[idx] = wt;
                }
            }
        });

        // v0.9.3: Global shift alignment + SAD rejection (ZERO rectangular 6x6 tile seams!)
        const int searchR = 16;
        const int cx0 = std::max(searchR + 4, w / 6);
        const int cy0 = std::max(searchR + 4, h / 6);
        const int cx1 = std::min(w - searchR - 4, (w * 5) / 6);
        const int cy1 = std::min(h - searchR - 4, (h * 5) / 6);

        for (int f = 1; f < numFrames; ++f) {
            const uint32_t* sec = reinterpret_cast<const uint32_t*>(ptrs[f]);

            // 1. Coarse global search (step 2 in shift, step 12 in pixels)
            int bdx = 0, bdy = 0;
            long bestSad = 1L << 60;
            long sampleCount = 0;
            for (int dy = -searchR; dy <= searchR; dy += 2) {
                for (int dx = -searchR; dx <= searchR; dx += 2) {
                    long sad = 0;
                    long cnt = 0;
                    for (int y = cy0; y < cy1; y += 12) {
                        int rr = y * w;
                        int sr = (y + dy) * w;
                        for (int x = cx0; x < cx1; x += 12) {
                            sad += static_cast<long>(std::fabs(lumaOf(ref[rr + x]) - lumaOf(sec[sr + x + dx])));
                            cnt++;
                        }
                    }
                    if (sad < bestSad) { bestSad = sad; bdx = dx; bdy = dy; sampleCount = cnt; }
                }
            }

            // 2. Fine +-1px refinement around best coarse global shift
            int fdx = bdx, fdy = bdy;
            for (int dy = bdy - 1; dy <= bdy + 1; ++dy) {
                for (int dx = bdx - 1; dx <= bdx + 1; ++dx) {
                    if (dx < -searchR || dx > searchR || dy < -searchR || dy > searchR) continue;
                    long sad = 0;
                    long cnt = 0;
                    for (int y = cy0; y < cy1; y += 10) {
                        int rr = y * w;
                        int sr = (y + dy) * w;
                        for (int x = cx0; x < cx1; x += 10) {
                            sad += static_cast<long>(std::fabs(lumaOf(ref[rr + x]) - lumaOf(sec[sr + x + dx])));
                            cnt++;
                        }
                    }
                    if (sad < bestSad) { bestSad = sad; fdx = dx; fdy = dy; sampleCount = cnt; }
                }
            }

            // 3. Reject heavily shifted/shaky frames instead of tearing geometry
            float meanDiff = sampleCount > 0 ? static_cast<float>(bestSad) / static_cast<float>(sampleCount) : 999.0f;
            if (!adaptiveHdr && meanDiff > 34.0f) continue;

            // Merge with uniform global shift (no seam artifacts ever!)
            runStrips(h, [&](int y0, int y1) {
                for (int y = y0; y < y1; ++y) {
                    int r = y * w;
                    for (int x = 0; x < w; ++x) {
                        int sx = std::clamp(x + fdx, 0, w - 1);
                        int sy = std::clamp(y + fdy, 0, h - 1);
                        int sIdx = sy * w + sx;
                        int dIdx = r + x;

                        uint32_t rc = ref[dIdx];
                        uint32_t sc = sec[sIdx];

                        float rr = (rc >> 16) & 0xFF, rg = (rc >> 8) & 0xFF, rb = rc & 0xFF;
                        float sr = (sc >> 16) & 0xFF, sg = (sc >> 8) & 0xFF, sb = sc & 0xFF;

                        float wt = 1.0f;
                        if (adaptiveHdr) {
                            wt = mertensWeight(
                                sc,
                                sec[sy * w + std::max(0, sx - 1)],
                                sec[sy * w + std::min(w - 1, sx + 1)],
                                sec[std::max(0, sy - 1) * w + sx],
                                sec[std::min(h - 1, sy + 1) * w + sx]
                            );
                        } else {
                            // Ghost rejection when merging identical exposure frames
                            float diff = std::fabs(sr - rr) + std::fabs(sg - rg) + std::fabs(sb - rb);
                            wt = diff < 28.0f ? 1.0f : (diff < 65.0f ? 0.35f : 0.0f);
                        }

                        if (wt > 0.0f) {
                            accR[dIdx] += sr * wt;
                            accG[dIdx] += sg * wt;
                            accB[dIdx] += sb * wt;
                            accW[dIdx] += wt;
                        }
                    }
                }
            });
        }

        runStrips(h, [&](int y0, int y1) {
            for (int i = y0 * w; i < y1 * w; ++i) {
                float inv = 1.0f / std::max(accW[i], 1e-4f);
                work[i] = (0xFFu << 24) |
                          (static_cast<uint32_t>(clampU8(accR[i] * inv)) << 16) |
                          (static_cast<uint32_t>(clampU8(accG[i] * inv)) << 8) |
                          static_cast<uint32_t>(clampU8(accB[i] * inv));
            }
        });
    }

    // Release input frame arrays early to save RAM
    for (int i = 0; i < numFrames; ++i) {
        env->ReleaseIntArrayElements(jArrs[i], ptrs[i], JNI_ABORT);
        env->DeleteLocalRef(jArrs[i]);
    }

    // Focus-distance scene classification:
    // > 2.5D (~<40cm) = MACRO | < 0.5D (~>2m) = LANDSCAPE | else MID
    bool isMacro = focusDiopters > 2.5f;
    bool isLandscape = (focusDiopters >= 0.0f && focusDiopters < 0.5f);

    // -------------------------------------------------------------
    // STEP 2: Dehaze + Adaptive Tone Curve (deeper Leica blacks!)
    // -------------------------------------------------------------
    if (dehazeOn || adaptiveHdr || nightMode) {
        int hist[256] = {0};
        int sampled = 0;
        for (int i = 0; i < count; i += 6) {
            int yi = static_cast<int>(lumaOf(work[i]));
            hist[std::clamp(yi, 0, 255)]++;
            sampled++;
        }
        int p3 = 0, p99 = 255, acc = 0;
        for (int i = 0; i < 256; ++i) { acc += hist[i]; if (acc >= sampled * 0.03) { p3 = i; break; } }
        acc = 0;
        for (int i = 255; i >= 0; --i) { acc += hist[i]; if (acc >= sampled * 0.01) { p99 = i; break; } }

        float dhzMul = (dehazePct / 55.0f) * (isLandscape ? 1.15f : 0.85f);
        float veil = dehazeOn ? clampf(p3 * lensDehaze * dhzMul, 0.0f, 28.0f) : 0.0f;
        float span = std::max(165.0f, std::max(static_cast<float>(p99), 240.0f) - veil);
        float shadowLift = nightMode ? 0.18f : (adaptiveHdr ? clampf((36 - p3) / 140.0f, 0.0f, 0.14f) : 0.0f);

        uint8_t lut[256];
        for (int i = 0; i < 256; ++i) {
            float v = dehazeOn ? ((i - veil) / span) : (i / 255.0f);
            v = clampf(v, 0.0f, 1.0f);
            if (shadowLift > 0.0f) v += shadowLift * (1.0f - v) * (1.0f - v) * v * 2.0f;
            // Smooth highlight roll-off shoulder to protect plates, skin & sky
            if (v > 0.68f) {
                float t = (v - 0.68f) / 0.32f;
                v -= t * t * (nightMode ? 0.14f : 0.10f);
            }
            lut[i] = clampU8(v * 255.0f);
        }

        runStrips(h, [&](int y0, int y1) {
            for (int i = y0 * w; i < y1 * w; ++i) {
                uint32_t p = work[i];
                work[i] = (0xFFu << 24) |
                          (static_cast<uint32_t>(lut[(p >> 16) & 0xFF]) << 16) |
                          (static_cast<uint32_t>(lut[(p >> 8) & 0xFF]) << 8) |
                          static_cast<uint32_t>(lut[p & 0xFF]);
            }
        });
    }

    // -------------------------------------------------------------
    // STEP 3: Shadow-aware Chroma/Luma Split Denoise (fast C++)
    // -------------------------------------------------------------
    if (smartDenoise && denoisePct > 0) {
        std::vector<uint32_t> src = work;
        float mul = (denoisePct / 55.0f) * (nightMode ? 1.25f : 1.0f);
        float cBase = std::min(1.0f, lensChromaNr * mul);
        float lBase = std::min(0.45f, lensLumaNr * mul * (isMacro ? 0.65f : 1.0f)); // Keep macro crisp!
        float edgeBase = nightMode ? 20.0f : 16.0f;

        runStrips(h, [&](int y0, int y1) {
            int ys = std::max(1, y0), ye = std::min(h - 1, y1);
            for (int y = ys; y < ye; ++y) {
                int row = y * w;
                for (int x = 1; x < w - 1; ++x) {
                    int idx = row + x;
                    uint32_t c = src[idx];
                    float cr = (c >> 16) & 0xFF, cg = (c >> 8) & 0xFF, cb = c & 0xFF;
                    float cy = 0.299f * cr + 0.587f * cg + 0.114f * cb;

                    float shBoost = 1.0f + (1.0f - cy / 255.0f) * 0.9f;
                    float edge = edgeBase * shBoost;
                    float cStr = cBase * shBoost;
                    float lStr = lBase * shBoost;

                    float sY = cy, sCb = cb - cy, sCr = cr - cy, wY = 1.0f, wC = 1.0f;
                    const int nIdx[4] = {idx - 1, idx + 1, idx - w, idx + w};
                    for (int k = 0; k < 4; ++k) {
                        uint32_t np = src[nIdx[k]];
                        float nr = (np >> 16) & 0xFF, ng = (np >> 8) & 0xFF, nb = np & 0xFF;
                        float ny = 0.299f * nr + 0.587f * ng + 0.114f * nb;
                        float dY = std::fabs(ny - cy);
                        if (dY < edge) {
                            float wy = (1.0f - dY / edge) * lStr;
                            sY += ny * wy; wY += wy;
                        }
                        if (dY < edge * 1.9f) {
                            float wc = (1.0f - dY / (edge * 1.9f)) * cStr;
                            sCb += (nb - ny) * wc; sCr += (nr - ny) * wc; wC += wc;
                        }
                    }
                    float fy = sY / wY, fcb = sCb / wC, fcr = sCr / wC;
                    float fr = fy + fcr;
                    float fb = fy + fcb;
                    float fg = (fy - 0.299f * fr - 0.114f * fb) / 0.587f;
                    work[idx] = (0xFFu << 24) |
                                (static_cast<uint32_t>(clampU8(fr)) << 16) |
                                (static_cast<uint32_t>(clampU8(fg)) << 8) |
                                static_cast<uint32_t>(clampU8(fb));
                }
            }
        });
    }

    // -------------------------------------------------------------
    // STEP 4: Subtle CineStill-style Halation/Bloom on bright lights
    // -------------------------------------------------------------
    if (halationOn) {
        std::vector<uint32_t> src = work;
        runStrips(h, [&](int y0, int y1) {
            int ys = std::max(2, y0), ye = std::min(h - 2, y1);
            for (int y = ys; y < ye; ++y) {
                int row = y * w;
                for (int x = 2; x < w - 2; ++x) {
                    int idx = row + x;
                    float bright = 0.0f;
                    const int offsets[4] = {-2, 2, -2 * w, 2 * w};
                    for (int k = 0; k < 4; ++k) {
                        float ly = lumaOf(src[idx + offsets[k]]) / 255.0f;
                        if (ly > 0.90f) bright += (ly - 0.90f) * 2.5f;
                    }
                    if (bright > 0.01f) {
                        uint32_t p = src[idx];
                        float r = ((p >> 16) & 0xFF) + bright * 18.0f;
                        float g = ((p >> 8) & 0xFF) + bright * 6.5f;
                        float b = (p & 0xFF) + bright * 3.0f;
                        work[idx] = (0xFFu << 24) |
                                    (static_cast<uint32_t>(clampU8(r)) << 16) |
                                    (static_cast<uint32_t>(clampU8(g)) << 8) |
                                    static_cast<uint32_t>(clampU8(b));
                    }
                }
            }
        });
    }

    // -------------------------------------------------------------
    // STEP 5: Camera Styles + Warmth / Contrast / Sat / Vignette / Grain
    // -------------------------------------------------------------
    float cx = w * 0.5f, cy = h * 0.5f;
    float maxDist2 = cx * cx + cy * cy;
    float warmShift = (warmth - 50) / 50.0f * 0.09f;
    float contrastMul = 0.75f + (contrastPct / 100.0f) * 0.65f;
    float satUser = 0.5f + (satPct / 100.0f) * 1.0f;
    float vigUser = vignettePct / 100.0f;
    float grainUser = (grainPct / 100.0f) * 0.055f;

    runStrips(h, [&](int y0, int y1) {
        uint32_t seed = static_cast<uint32_t>(y0 * 2654435761u + styleOrdinal * 97u + 13u);
        auto nextRand = [&seed]() {
            seed = seed * 1664525u + 1013904223u;
            return ((seed >> 8) & 0xFFFF) / 65535.0f - 0.5f;
        };

        for (int y = y0; y < y1; ++y) {
            float dy = y - cy;
            float dy2 = dy * dy;
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int i = row + x;
                uint32_t p = work[i];
                float r = ((p >> 16) & 0xFF) / 255.0f;
                float g = ((p >> 8) & 0xFF) / 255.0f;
                float b = (p & 0xFF) / 255.0f;
                float dx = x - cx;
                float r2 = (dx * dx + dy2) / maxDist2;

                if (styleOrdinal == 0) { // LEICA (refined v0.9.3: crisp blacks without blowout)
                    r = sCurve(std::max(0.0f, r - 0.012f) / 0.988f, 1.12f * (0.85f + contrastMul * 0.15f));
                    g = sCurve(std::max(0.0f, g - 0.012f) / 0.988f, 1.11f * (0.85f + contrastMul * 0.15f));
                    b = sCurve(std::max(0.0f, b - 0.012f) / 0.988f, 1.10f * (0.85f + contrastMul * 0.15f));
                    float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                    r = lum + (r - lum) * (1.04f * satUser) + (lum - 0.38f) * 0.018f;
                    g = lum + (g - lum) * (1.02f * satUser);
                    b = lum + (b - lum) * (1.00f * satUser) + (0.38f - lum) * 0.014f;
                    float vig = 1.0f - r2 * (0.18f + vigUser * 0.20f);
                    r *= vig; g *= vig; b *= vig;
                } else if (styleOrdinal == 1) { // KODAK
                    r = 0.050f + 0.91f * sCurve(r, 1.08f * contrastMul);
                    g = 0.042f + 0.90f * sCurve(g, 1.06f * contrastMul);
                    b = 0.046f + 0.84f * sCurve(b, 1.04f * contrastMul);
                    float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                    r = (lum + (r - lum) * (1.14f * satUser)) * 1.055f;
                    g = (lum + (g - lum) * (1.03f * satUser)) * 1.01f;
                    b = (lum + (b - lum) * (0.88f * satUser)) * 0.92f;
                    float vig = 1.0f - r2 * (0.14f + vigUser * 0.18f);
                    r *= vig; g *= vig; b *= vig;
                } else if (styleOrdinal == 2) { // FUJI
                    r = sCurve(r, 1.15f * contrastMul);
                    g = sCurve(g, 1.18f * contrastMul);
                    b = sCurve(b, 1.20f * contrastMul);
                    float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                    r = (lum + (r - lum) * (0.86f * satUser)) * 0.96f;
                    g = (lum + (g - lum) * (1.08f * satUser)) * 1.02f;
                    b = (lum + (b - lum) * (1.16f * satUser)) * 1.07f;
                    float vig = 1.0f - r2 * (0.12f + vigUser * 0.16f);
                    r *= vig; g *= vig; b *= vig;
                } else if (styleOrdinal == 4) { // B&W
                    float ym = 0.52f * r + 0.36f * g + 0.12f * b;
                    ym = sCurve(std::max(0.0f, ym - 0.025f) / 0.975f, 1.48f * contrastMul);
                    float vig = 1.0f - r2 * (0.24f + vigUser * 0.25f);
                    r = g = b = ym * vig;
                } else { // NAT
                    float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                    r = lum + (r - lum) * (0.94f * satUser);
                    g = lum + (g - lum) * (0.94f * satUser);
                    b = lum + (b - lum) * (0.94f * satUser);
                }

                r += warmShift;
                b -= warmShift;
                if (grainUser > 0.002f && styleOrdinal != 3) {
                    float gr = nextRand() * grainUser;
                    r += gr; g += gr; b += gr;
                }

                work[i] = (0xFFu << 24) |
                          (static_cast<uint32_t>(clampU8(r * 255.0f)) << 16) |
                          (static_cast<uint32_t>(clampU8(g * 255.0f)) << 8) |
                          static_cast<uint32_t>(clampU8(b * 255.0f));
            }
        }
    });

    // -------------------------------------------------------------
    // STEP 6: Focus-Adaptive Coring Unsharp Mask (Macro=Texture, Landscape=Soft)
    // -------------------------------------------------------------
    float sceneSharpenMul = isMacro ? 1.05f : (isLandscape ? 0.50f : 0.82f);
    float sharpAmt = clampf(lensSharpen * (sharpenPct / 35.0f) * sceneSharpenMul, 0.0f, 0.36f);
    if (sharpAmt > 0.04f) {
        std::vector<uint32_t> src = work;
        const float coring = isMacro ? 12.0f : 13.0f;
        const float maxDelta = isMacro ? 13.0f : 11.0f;
        runStrips(h, [&](int y0, int y1) {
            int ys = std::max(1, y0), ye = std::min(h - 1, y1);
            for (int y = ys; y < ye; ++y) {
                int row = y * w;
                for (int x = 1; x < w - 1; ++x) {
                    int i = row + x;
                    uint32_t c = src[i], l = src[i - 1], r = src[i + 1], u = src[i - w], d = src[i + w];
                    float cr = (c >> 16) & 0xFF, cg = (c >> 8) & 0xFF, cb = c & 0xFF;
                    float ar = (((l >> 16) & 0xFF) + ((r >> 16) & 0xFF) + ((u >> 16) & 0xFF) + ((d >> 16) & 0xFF)) * 0.25f;
                    float ag = (((l >> 8) & 0xFF) + ((r >> 8) & 0xFF) + ((u >> 8) & 0xFF) + ((d >> 8) & 0xFF)) * 0.25f;
                    float ab = ((l & 0xFF) + (r & 0xFF) + (u & 0xFF) + (d & 0xFF)) * 0.25f;
                    float dr = cr - ar, dg = cg - ag, db = cb - ab;
                    if (std::fabs(0.299f * dr + 0.587f * dg + 0.114f * db) < coring) continue;
                    work[i] = (0xFFu << 24) |
                              (static_cast<uint32_t>(clampU8(cr + clampf(dr * sharpAmt, -maxDelta, maxDelta))) << 16) |
                              (static_cast<uint32_t>(clampU8(cg + clampf(dg * sharpAmt, -maxDelta, maxDelta))) << 8) |
                              static_cast<uint32_t>(clampU8(cb + clampf(db * sharpAmt, -maxDelta, maxDelta)));
                }
            }
        });
    }

    env->SetIntArrayRegion(outPixels, 0, count, reinterpret_cast<const jint*>(work.data()));
}
