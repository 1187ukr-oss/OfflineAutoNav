// OfflineAutoNav — нативний модуль комп'ютерного зору (NDK, без сторонніх бібліотек).
//  * Візуальна одометрія: блочний optical flow (SAD) у смузі горизонту (рискання) та дороги (швидкість).
//  * Детектор ґрунтового покриття: текстура, розмітка, «коричневий» колір у зоні дороги.
//  * Детектор круглих червоних знаків (обмеження швидкості) на YUV_420_888.

#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <vector>
#include <algorithm>

#define LOG_TAG "OAN/vision"

namespace {

struct FlowState {
    std::vector<uint8_t> prev;
    std::vector<uint8_t> curr;
    int w = 0;
    int h = 0;
    bool hasPrev = false;
};

inline uint8_t clampU8(int v) { return (uint8_t) (v < 0 ? 0 : (v > 255 ? 255 : v)); }

// Зменшення Y-площини з поворотом у «вертикальну» орієнтацію (rotation — як ImageInfo.rotationDegrees).
void downsampleRotate(const uint8_t *y, int width, int height, int rowStride, int rotation,
                      int step, std::vector<uint8_t> &out, int &ow, int &oh) {
    int sw = width / step;
    int sh = height / step;
    if (rotation == 90 || rotation == 270) { ow = sh; oh = sw; } else { ow = sw; oh = sh; }
    out.assign((size_t) ow * oh, 0);
    for (int sy = 0; sy < sh; ++sy) {
        for (int sx = 0; sx < sw; ++sx) {
            // усереднення 2x2 у межах кроку для зменшення шуму
            int x0 = sx * step, y0 = sy * step;
            int acc = y[y0 * rowStride + x0] + y[y0 * rowStride + std::min(x0 + 1, width - 1)] +
                      y[std::min(y0 + 1, height - 1) * rowStride + x0] +
                      y[std::min(y0 + 1, height - 1) * rowStride + std::min(x0 + 1, width - 1)];
            uint8_t v = (uint8_t) (acc >> 2);
            int dx, dy;
            switch (rotation) {
                case 90:  dx = sh - 1 - sy; dy = sx; break;
                case 180: dx = sw - 1 - sx; dy = sh - 1 - sy; break;
                case 270: dx = sy; dy = sw - 1 - sx; break;
                default:  dx = sx; dy = sy; break;
            }
            out[(size_t) dy * ow + dx] = v;
        }
    }
}

struct BlockMatch { float dx; float dy; bool ok; };

BlockMatch matchBlock(const std::vector<uint8_t> &prev, const std::vector<uint8_t> &curr, int w, int h,
                      int bx, int by, int bs, int range) {
    BlockMatch r{0, 0, false};
    if (bx - range < 0 || by - range < 0 || bx + bs + range >= w || by + bs + range >= h) return r;
    // текстура блоку (відкидаємо однорідні ділянки — небо, гладкий асфальт)
    int mean = 0;
    for (int j = 0; j < bs; ++j) for (int i = 0; i < bs; ++i) mean += prev[(size_t) (by + j) * w + bx + i];
    mean /= bs * bs;
    int var = 0;
    for (int j = 0; j < bs; ++j) for (int i = 0; i < bs; ++i) {
        int d = prev[(size_t) (by + j) * w + bx + i] - mean;
        var += d * d;
    }
    var /= bs * bs;
    if (var < 40) return r;
    int best = INT32_MAX, second = INT32_MAX, bdx = 0, bdy = 0;
    for (int oy = -range; oy <= range; ++oy) {
        for (int ox = -range; ox <= range; ++ox) {
            int sad = 0;
            for (int j = 0; j < bs && sad < best; ++j) {
                const uint8_t *p = &prev[(size_t) (by + j) * w + bx];
                const uint8_t *c = &curr[(size_t) (by + j + oy) * w + bx + ox];
                for (int i = 0; i < bs; ++i) sad += std::abs((int) p[i] - (int) c[i]);
            }
            if (sad < best) { second = best; best = sad; bdx = ox; bdy = oy; }
            else if (sad < second) { second = sad; }
        }
    }
    // неоднозначний збіг
    if (second != INT32_MAX && best * 10 > second * 9) return r;
    r.dx = (float) bdx; r.dy = (float) bdy; r.ok = true;
    return r;
}

float median(std::vector<float> &v) {
    if (v.empty()) return 0.f;
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_ua_offlineautonav_vision_NativeVision_create(JNIEnv *, jobject) {
    return (jlong) new FlowState();
}

JNIEXPORT void JNICALL
Java_ua_offlineautonav_vision_NativeVision_release(JNIEnv *, jobject, jlong handle) {
    delete (FlowState *) handle;
}

// out: [0] dxFar (повнороздільні пікселі/кадр, по горизонталі у вертикальній орієнтації)
//      [1] dyRoad (повнороздільні пікселі/кадр, рух дороги вниз)
//      [2] впевненість 0..1
//      [3] оцінка ґрунтового покриття 0..1
//      [4] середня яскравість 0..255
//      [5] ширина вертикального кадру, [6] висота вертикального кадру (повна роздільність)
JNIEXPORT jboolean JNICALL
Java_ua_offlineautonav_vision_NativeVision_processFlow(JNIEnv *env, jobject, jlong handle,
                                                      jobject yBuf, jobject uBuf, jobject vBuf,
                                                      jint width, jint height, jint yRowStride,
                                                      jint uvRowStride, jint uvPixelStride,
                                                      jint rotation, jfloatArray outArr) {
    auto *st = (FlowState *) handle;
    auto *y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *u = (const uint8_t *) env->GetDirectBufferAddress(uBuf);
    auto *v = (const uint8_t *) env->GetDirectBufferAddress(vBuf);
    if (!st || !y || env->GetArrayLength(outArr) < 7) return JNI_FALSE;

    int step = std::max(2, width / 160);
    int ow = 0, oh = 0;
    downsampleRotate(y, width, height, yRowStride, rotation, step, st->curr, ow, oh);

    float out[7] = {0, 0, 0, 0, 0, 0, 0};
    bool upright90 = (rotation == 90 || rotation == 270);
    out[5] = (float) (upright90 ? height : width);
    out[6] = (float) (upright90 ? width : height);

    // яскравість
    long sum = 0;
    for (uint8_t p: st->curr) sum += p;
    out[4] = st->curr.empty() ? 0.f : (float) sum / (float) st->curr.size();

    if (st->hasPrev && st->w == ow && st->h == oh) {
        const int bs = 8, range = 6;
        std::vector<float> farDx, roadDy;
        int farTop = (int) (oh * 0.28f), farBot = (int) (oh * 0.50f);
        int roadTop = (int) (oh * 0.62f), roadBot = (int) (oh * 0.92f);
        int total = 0;
        for (int by = farTop; by + bs < farBot; by += bs) {
            for (int bx = range; bx + bs + range < ow; bx += bs) {
                total++;
                BlockMatch m = matchBlock(st->prev, st->curr, ow, oh, bx, by, bs, range);
                if (m.ok) farDx.push_back(m.dx);
            }
        }
        for (int by = roadTop; by + bs < roadBot; by += bs) {
            for (int bx = ow / 4; bx + bs < ow * 3 / 4; bx += bs) {
                total++;
                BlockMatch m = matchBlock(st->prev, st->curr, ow, oh, bx, by, bs, range);
                if (m.ok) roadDy.push_back(m.dy);
            }
        }
        int good = (int) (farDx.size() + roadDy.size());
        out[0] = median(farDx) * (float) step;
        out[1] = median(roadDy) * (float) step;
        out[2] = total > 0 ? (float) good / (float) total : 0.f;
    }

    // Детектор ґрунту у зоні дороги (центр-низ кадру)
    {
        int x0 = ow * 3 / 10, x1 = ow * 7 / 10, y0 = oh * 13 / 20, y1 = oh * 19 / 20;
        double lap = 0;
        int n = 0, bright = 0;
        long mean = 0;
        for (int yy = y0; yy < y1; ++yy) for (int xx = x0; xx < x1; ++xx) mean += st->curr[(size_t) yy * ow + xx];
        int cnt = std::max(1, (x1 - x0) * (y1 - y0));
        int m = (int) (mean / cnt);
        for (int yy = y0 + 1; yy < y1 - 1; ++yy) {
            for (int xx = x0 + 1; xx < x1 - 1; ++xx) {
                int c = st->curr[(size_t) yy * ow + xx];
                int l = 4 * c - st->curr[(size_t) yy * ow + xx - 1] - st->curr[(size_t) yy * ow + xx + 1]
                        - st->curr[(size_t) (yy - 1) * ow + xx] - st->curr[(size_t) (yy + 1) * ow + xx];
                lap += std::abs(l);
                if (c > m + 45) bright++;
                n++;
            }
        }
        double texture = n > 0 ? lap / n : 0;
        double markings = n > 0 ? (double) bright / n : 0;
        // коричневий відтінок (ґрунт / пісок) у зоні дороги — з кольорових площин
        double brown = 0;
        if (u && v) {
            int bc = 0, tc = 0;
            int ys = height * 13 / 20, ye = height * 19 / 20, xs = width * 3 / 10, xe = width * 7 / 10;
            if (rotation == 90 || rotation == 270) {
                // у сирому кадрі зона дороги лежить уздовж іншої осі
                xs = (rotation == 90) ? width * 1 / 20 : width * 13 / 20;
                xe = (rotation == 90) ? width * 7 / 20 : width * 19 / 20;
                ys = height * 3 / 10; ye = height * 7 / 10;
            }
            for (int yy = ys; yy < ye; yy += 8) {
                for (int xx = xs; xx < xe; xx += 8) {
                    int ui = (yy / 2) * uvRowStride + (xx / 2) * uvPixelStride;
                    int U = u[ui], V = v[ui];
                    if (U < 122 && V > 134 && V < 175) bc++;
                    tc++;
                }
            }
            brown = tc > 0 ? (double) bc / tc : 0;
        }
        double t = 1.0 / (1.0 + std::exp(-(texture - 14.0) / 3.0));
        double score = 0.55 * t + 0.45 * std::min(1.0, brown * 2.5);
        score *= (1.0 - std::min(0.8, markings * 12.0));
        out[3] = (float) std::max(0.0, std::min(1.0, score));
    }

    std::swap(st->prev, st->curr);
    st->w = ow; st->h = oh; st->hasPrev = true;
    env->SetFloatArrayRegion(outArr, 0, 7, out);
    return JNI_TRUE;
}

// Пошук круглих червоних знаків. out: [x, y, w, h, score] * maxCount у координатах сирого кадру.
JNIEXPORT jint JNICALL
Java_ua_offlineautonav_vision_NativeVision_detectRedCircles(JNIEnv *env, jobject,
                                                           jobject yBuf, jobject uBuf, jobject vBuf,
                                                           jint width, jint height, jint yRowStride,
                                                           jint uvRowStride, jint uvPixelStride,
                                                           jfloatArray outArr, jint maxCount) {
    auto *y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *u = (const uint8_t *) env->GetDirectBufferAddress(uBuf);
    auto *v = (const uint8_t *) env->GetDirectBufferAddress(vBuf);
    if (!y || !u || !v) return 0;
    const int step = std::max(2, width / 320);
    const int mw = width / step, mh = height / step;
    std::vector<uint8_t> mask((size_t) mw * mh, 0);
    for (int my = 0; my < mh; ++my) {
        int yy = my * step;
        for (int mx = 0; mx < mw; ++mx) {
            int xx = mx * step;
            int ui = (yy / 2) * uvRowStride + (xx / 2) * uvPixelStride;
            int U = u[ui], V = v[ui], Y = y[yy * yRowStride + xx];
            if (V > 150 && V - U > 38 && Y > 35) mask[(size_t) my * mw + mx] = 1;
        }
    }
    std::vector<int> label((size_t) mw * mh, 0);
    std::vector<int> stack;
    std::vector<float> results;
    int nextLabel = 1;
    for (int start = 0; start < mw * mh; ++start) {
        if (!mask[start] || label[start]) continue;
        int lab = nextLabel++;
        int minX = mw, minY = mh, maxX = 0, maxY = 0, count = 0;
        stack.clear();
        stack.push_back(start);
        label[start] = lab;
        while (!stack.empty()) {
            int p = stack.back();
            stack.pop_back();
            int px = p % mw, py = p / mw;
            count++;
            minX = std::min(minX, px); maxX = std::max(maxX, px);
            minY = std::min(minY, py); maxY = std::max(maxY, py);
            const int nb[4] = {p - 1, p + 1, p - mw, p + mw};
            for (int k = 0; k < 4; ++k) {
                int q = nb[k];
                if (q < 0 || q >= mw * mh) continue;
                if ((k == 0 && px == 0) || (k == 1 && px == mw - 1)) continue;
                if (mask[q] && !label[q]) { label[q] = lab; stack.push_back(q); }
            }
        }
        int bw = maxX - minX + 1, bh = maxY - minY + 1;
        if (bw < 6 || bh < 6 || bw > mw / 3 || bh > mh / 2) continue;
        float aspect = (float) bw / (float) bh;
        if (aspect < 0.7f || aspect > 1.4f) continue;
        float fill = (float) count / (float) (bw * bh);
        if (fill < 0.12f || fill > 0.62f) continue;
        // центр знака має бути світлим (білий фон з цифрами) і не червоним
        int cx0 = minX + bw * 3 / 10, cx1 = maxX - bw * 3 / 10, cy0 = minY + bh * 3 / 10, cy1 = maxY - bh * 3 / 10;
        int inner = 0, innerRed = 0;
        long innerY = 0;
        for (int yy = cy0; yy <= cy1; ++yy) for (int xx = cx0; xx <= cx1; ++xx) {
            inner++;
            if (mask[(size_t) yy * mw + xx]) innerRed++;
            innerY += y[(yy * step) * yRowStride + xx * step];
        }
        if (inner == 0) continue;
        float redFrac = (float) innerRed / (float) inner;
        float meanY = (float) innerY / (float) inner;
        if (redFrac > 0.3f || meanY < 90.f) continue;
        float score = (1.f - std::fabs(1.f - aspect)) * 0.4f + (1.f - redFrac) * 0.3f + std::min(1.f, meanY / 200.f) * 0.3f;
        results.push_back((float) (minX * step));
        results.push_back((float) (minY * step));
        results.push_back((float) (bw * step));
        results.push_back((float) (bh * step));
        results.push_back(score);
        if ((int) results.size() / 5 >= maxCount) break;
    }
    int n = (int) results.size() / 5;
    int cap = env->GetArrayLength(outArr) / 5;
    n = std::min(n, cap);
    if (n > 0) env->SetFloatArrayRegion(outArr, 0, n * 5, results.data());
    return n;
}

} // extern "C"
