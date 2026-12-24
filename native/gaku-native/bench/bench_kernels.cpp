#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "gaku_native/frame_diff.h"
#include "gaku_native/gdict_format.h"
#include "gaku_native/gdict_index.h"
#include "gaku_native/ocr_postproc.h"
#include "gaku_native/ocr_preproc.h"

namespace {

using Clock = std::chrono::steady_clock;

// Baseline naive scalar implementations (representing pre-optimization "BEFORE" code)
// so hyperfine and steady_clock can measure real wall-clock speedups alongside llvm-mca.

uint32_t before_luma_tile_sad(
    const uint8_t* curr, const uint8_t* ref, uint16_t* out_tile, uint8_t deadband) {
    std::memset(out_tile, 0, sizeof(uint16_t) * gaku::kNumTiles);
    uint32_t total = 0;
    for (int32_t y = 0; y < gaku::kLumaH; ++y) {
        for (int32_t x = 0; x < gaku::kLumaW; ++x) {
            int32_t d = static_cast<int32_t>(curr[y * gaku::kLumaW + x]) -
                        static_cast<int32_t>(ref[y * gaku::kLumaW + x]);
            int32_t ad = d < 0 ? -d : d;
            uint16_t db = ad > deadband ? static_cast<uint16_t>(ad - deadband) : 0;
            out_tile[(y >> 3) * gaku::kTileCols + (x >> 3)] += db;
            total += db;
        }
    }
    return total;
}

void before_det_preproc_nhwc(
    const uint8_t* src, int32_t stride, int32_t sw, int32_t sh,
    float* dst, int32_t dw, int32_t dh, int32_t vw, int32_t vh) {
    const float sx = static_cast<float>(sw) / static_cast<float>(vw);
    const float sy = static_cast<float>(sh) / static_cast<float>(vh);
    const float mean[3] = {0.485f, 0.456f, 0.406f};
    const float stdv[3] = {0.229f, 0.224f, 0.225f};
    std::memset(dst, 0, static_cast<size_t>(dw) * dh * 3 * sizeof(float));
    for (int32_t dy = 0; dy < vh; ++dy) {
        float fy = std::max(0.0f, (dy + 0.5f) * sy - 0.5f);
        int32_t y0 = std::min(static_cast<int32_t>(fy), sh - 1);
        int32_t y1 = std::min(y0 + 1, sh - 1);
        float wy = fy - y0;
        for (int32_t dx = 0; dx < vw; ++dx) {
            float fx = std::max(0.0f, (dx + 0.5f) * sx - 0.5f);
            int32_t x0 = std::min(static_cast<int32_t>(fx), sw - 1);
            int32_t x1 = std::min(x0 + 1, sw - 1);
            float wx = fx - x0;
            const uint8_t* p00 = src + y0 * stride + x0 * 4;
            const uint8_t* p01 = src + y0 * stride + x1 * 4;
            const uint8_t* p10 = src + y1 * stride + x0 * 4;
            const uint8_t* p11 = src + y1 * stride + x1 * 4;
            float bgr[3];
            for (int c = 0; c < 3; ++c) {
                int sc = 2 - c;
                float top = p00[sc] + wx * (p01[sc] - p00[sc]);
                float bot = p10[sc] + wx * (p11[sc] - p10[sc]);
                bgr[c] = ((top + wy * (bot - top)) / 255.0f - mean[c]) / stdv[c];
            }
            float* o = dst + (dy * dw + dx) * 3;
            o[0] = bgr[0]; o[1] = bgr[1]; o[2] = bgr[2];
        }
    }
}

void before_ctc_argmax_scalar(const float* row, int32_t K, int32_t* out_idx, float* out_val) {
    int32_t bi = 0;
    float bp = row[0];
    for (int32_t c = 1; c < K; ++c) {
        float v = row[c];
        if (v > bp) {
            bp = v;
            bi = c;
        }
    }
    *out_idx = bi;
    *out_val = bp;
}

int32_t before_kanji_bsearch_branchy(
    const gaku::gdict::KanjiIndexEntry* entries, uint32_t count, uint32_t cp) {
    int32_t lo = 0, hi = static_cast<int32_t>(count) - 1;
    while (lo <= hi) {
        int32_t mid = lo + ((hi - lo) >> 1);
        uint32_t v = entries[mid].codepoint;
        if (v == cp) return mid;
        if (v < cp) lo = mid + 1;
        else hi = mid - 1;
    }
    return -1;
}

int32_t before_db_dfs_ccl(
    const float* prob, int32_t d, int32_t nw, int32_t nh,
    float detT, float boxT, float unclip, float scale, int32_t origW, int32_t origH,
    gaku::DbBox* out, int32_t max_boxes) {
    std::vector<uint8_t> vis(nw * nh, 0);
    std::vector<int32_t> stack(nw * nh);
    int32_t n = 0;
    for (int32_t y0 = 0; y0 < nh; ++y0) {
        for (int32_t x0 = 0; x0 < nw; ++x0) {
            int32_t i0 = y0 * nw + x0;
            if (vis[i0] || prob[y0 * d + x0] <= detT) continue;
            int32_t sp = 0;
            stack[sp++] = i0;
            vis[i0] = 1;
            int32_t minX = x0, maxX = x0, minY = y0, maxY = y0, cnt = 0;
            double sum = 0.0;
            while (sp > 0) {
                int32_t i = stack[--sp];
                int32_t x = i % nw, y = i / nw;
                cnt++;
                sum += prob[y * d + x];
                if (x < minX) minX = x; if (x > maxX) maxX = x;
                if (y < minY) minY = y; if (y > maxY) maxY = y;
                for (int32_t dy = -1; dy <= 1; ++dy)
                    for (int32_t dx = -1; dx <= 1; ++dx) {
                        int32_t nx = x + dx, ny = y + dy;
                        if (nx < 0 || ny < 0 || nx >= nw || ny >= nh) continue;
                        int32_t j = ny * nw + nx;
                        if (!vis[j] && prob[ny * d + nx] > detT) { vis[j] = 1; stack[sp++] = j; }
                    }
            }
            int32_t bw = maxX - minX + 1, bh = maxY - minY + 1;
            if (cnt < 4 || std::min(bw, bh) < 3) continue;
            if (sum / cnt < boxT) continue;
            if (n < max_boxes) {
                float dist = (bw * bh * unclip) / (2.0f * (bw + bh));
                int32_t l = std::clamp(static_cast<int32_t>(std::lround((minX - dist) / scale)), 0, origW - 1);
                int32_t t = std::clamp(static_cast<int32_t>(std::lround((minY - dist) / scale)), 0, origH - 1);
                int32_t r = std::clamp(static_cast<int32_t>(std::lround((maxX + 1 + dist) / scale)), l + 1, origW);
                int32_t b = std::clamp(static_cast<int32_t>(std::lround((maxY + 1 + dist) / scale)), t + 1, origH);
                out[n++] = {l, t, r, b, static_cast<float>(sum / cnt)};
            }
        }
    }
    return n;
}

}  // namespace

int main(int argc, char** argv) {
    std::string mode = "all";
    std::string kernel = "all";
    for (int i = 1; i + 1 < argc; i += 2) {
        if (std::strcmp(argv[i], "--mode") == 0) mode = argv[i + 1];
        else if (std::strcmp(argv[i], "--kernel") == 0) kernel = argv[i + 1];
    }

    volatile uint64_t sink = 0;

    // 1. Frame diff (1080x360 RGBA ROI + luma_tile_sad)
    if (kernel == "all" || kernel == "frame_diff") {
        std::vector<uint8_t> rgba(1080 * 360 * 4, 120);
        alignas(16) uint8_t luma[gaku::kLumaPixels], ref[gaku::kLumaPixels];
        for (int i = 0; i < gaku::kLumaPixels; ++i) {
            luma[i] = static_cast<uint8_t>((i * 31) & 0xFF);
            ref[i] = static_cast<uint8_t>((i * 17 + 40) & 0xFF);
        }
        uint16_t tiles[gaku::kNumTiles];
        constexpr int N = 50000;

        if (mode == "all" || mode == "before") {
            auto t0 = Clock::now();
            uint64_t acc = 0;
            for (int i = 0; i < N; ++i) acc += before_luma_tile_sad(luma, ref, tiles, 6);
            auto t1 = Clock::now();
            sink += acc;
            double us = std::chrono::duration<double, std::micro>(t1 - t0).count() / N;
            std::printf("frame_diff_sad  BEFORE: %.3f us/call\n", us);
        }
        if (mode == "all" || mode == "after") {
            auto t0 = Clock::now();
            uint64_t acc = 0;
            for (int i = 0; i < N; ++i) acc += gaku::luma_tile_sad(luma, ref, tiles, 6);
            auto t1 = Clock::now();
            sink += acc;
            double us = std::chrono::duration<double, std::micro>(t1 - t0).count() / N;
            std::printf("frame_diff_sad  AFTER : %.3f us/call\n", us);

            auto tr0 = Clock::now();
            for (int i = 0; i < 10000; ++i) {
                acc += gaku::roi_rgba_to_luma_tile_sad(
                    rgba.data(), 1080 * 4, 4, 1080, 360, 0, 0, 1080, 360, luma, ref, tiles, 6);
            }
            auto tr1 = Clock::now();
            sink += acc;
            double rus = std::chrono::duration<double, std::micro>(tr1 - tr0).count() / 10000.0;
            std::printf("roi_rgba_full   AFTER : %.3f us/call (1080x360 ROI)\n", rus);
        }
    }

    // 2. OCR Preproc (1080x720 -> 736x736 det NHWC)
    if (kernel == "all" || kernel == "ocr_preproc") {
        constexpr int SW = 1080, SH = 720, D = 736, VW = 736, VH = 491;
        std::vector<uint8_t> rgba(SW * SH * 4);
        for (size_t i = 0; i < rgba.size(); ++i) rgba[i] = static_cast<uint8_t>(i & 0xFF);
        std::vector<float> dst(D * D * 3);
        constexpr int N = 40;

        if (mode == "all" || mode == "before") {
            auto t0 = Clock::now();
            for (int i = 0; i < N; ++i) before_det_preproc_nhwc(rgba.data(), SW * 4, SW, SH, dst.data(), D, D, VW, VH);
            auto t1 = Clock::now();
            sink += static_cast<uint64_t>(dst[0] * 1000);
            double ms = std::chrono::duration<double, std::milli>(t1 - t0).count() / N;
            std::printf("det_preproc_736 BEFORE: %.3f ms/frame\n", ms);
        }
        if (mode == "all" || mode == "after") {
            auto t0 = Clock::now();
            for (int i = 0; i < N; ++i) {
                gaku::det_rgba_to_bgr_norm_nhwc(rgba.data(), SW * 4, 0, 0, SW, SH, dst.data(), D, D, VW, VH);
            }
            auto t1 = Clock::now();
            sink += static_cast<uint64_t>(dst[0] * 1000);
            double ms = std::chrono::duration<double, std::milli>(t1 - t0).count() / N;
            std::printf("det_preproc_736 AFTER : %.3f ms/frame\n", ms);
        }
    }

    // 3. CTC Argmax (T=80, K=6950 JP-pruned)
    if (kernel == "all" || kernel == "ctc") {
        constexpr int T = 80, K = 6950;
        std::vector<float> probs(T * K, 0.0001f);
        for (int t = 0; t < T; ++t) probs[t * K + ((t * 173) % K)] = 0.91f;
        constexpr int N = 500;

        if (mode == "all" || mode == "before") {
            auto t0 = Clock::now();
            int64_t acc = 0;
            for (int i = 0; i < N; ++i) {
                for (int t = 0; t < T; ++t) {
                    int32_t idx; float val;
                    before_ctc_argmax_scalar(probs.data() + t * K, K, &idx, &val);
                    acc += idx;
                }
            }
            auto t1 = Clock::now();
            sink += static_cast<uint64_t>(acc);
            double us = std::chrono::duration<double, std::micro>(t1 - t0).count() / N;
            std::printf("ctc_argmax_80x6950 BEFORE: %.1f us/line\n", us);
        }
        if (mode == "all" || mode == "after") {
            auto t0 = Clock::now();
            int64_t acc = 0;
            for (int i = 0; i < N; ++i) {
                for (int t = 0; t < T; ++t) {
                    int32_t idx; float val;
                    gaku::ctc_row_argmax_f32(probs.data() + t * K, K, &idx, &val);
                    acc += idx;
                }
            }
            auto t1 = Clock::now();
            sink += static_cast<uint64_t>(acc);
            double us = std::chrono::duration<double, std::micro>(t1 - t0).count() / N;
            std::printf("ctc_argmax_80x6950 AFTER : %.1f us/line\n", us);
        }
    }

    // 4. DB Threshold + CCL (736x736 with 12 realistic text boxes)
    if (kernel == "all" || kernel == "db") {
        constexpr int D = 736, NW = 736, NH = 491;
        std::vector<float> prob(D * D, 0.03f);
        for (int b = 0; b < 12; ++b) {
            int y0 = 20 + b * 36;
            for (int y = y0; y < y0 + 22; ++y)
                for (int x = 40; x < 620; ++x)
                    prob[y * D + x] = 0.82f;
        }
        gaku::DbBox boxes[64];
        constexpr int N = 100;

        if (mode == "all" || mode == "before") {
            auto t0 = Clock::now();
            int acc = 0;
            for (int i = 0; i < N; ++i) {
                acc += before_db_dfs_ccl(prob.data(), D, NW, NH, 0.2f, 0.45f, 1.4f, 0.68f, 1080, 720, boxes, 64);
            }
            auto t1 = Clock::now();
            sink += acc;
            double us = std::chrono::duration<double, std::micro>(t1 - t0).count() / N;
            std::printf("db_ccl_736      BEFORE: %.1f us/frame\n", us);
        }
        if (mode == "all" || mode == "after") {
            auto t0 = Clock::now();
            int acc = 0;
            for (int i = 0; i < N; ++i) {
                acc += gaku::db_threshold_ccl(prob.data(), D, NW, NH, 0.2f, 0.45f, 1.4f, 0.68f, 1080, 720, boxes, 64);
            }
            auto t1 = Clock::now();
            sink += acc;
            double us = std::chrono::duration<double, std::micro>(t1 - t0).count() / N;
            std::printf("db_ccl_736      AFTER : %.1f us/frame\n", us);
        }
    }

    // 5. GDict Branchless CSEL Binary Search (13,108 KANJIDIC2 entries, random queries -> branch mispredicts!)
    if (kernel == "all" || kernel == "gdict") {
        constexpr uint32_t KCNT = 13108;
        std::vector<gaku::gdict::KanjiIndexEntry> ktable(KCNT);
        for (uint32_t i = 0; i < KCNT; ++i) ktable[i] = {0x4E00u + i * 2, 0, 0};

        // Pseudo-random query stream (defeats branch predictor, exposes CSEL win!)
        constexpr uint32_t Q = 65536;
        std::vector<uint32_t> queries(Q);
        uint32_t rng = 0x12345678u;
        for (uint32_t i = 0; i < Q; ++i) {
            rng = rng * 1664525u + 1013904223u;
            queries[i] = 0x4E00u + (rng % KCNT) * 2;
        }
        constexpr int R = 10;

        if (mode == "all" || mode == "before") {
            auto t0 = Clock::now();
            int64_t acc = 0;
            for (int r = 0; r < R; ++r)
                for (uint32_t i = 0; i < Q; ++i)
                    acc += before_kanji_bsearch_branchy(ktable.data(), KCNT, queries[i]);
            auto t1 = Clock::now();
            sink += static_cast<uint64_t>(acc);
            double ns = std::chrono::duration<double, std::nano>(t1 - t0).count() / (static_cast<double>(R) * Q);
            std::printf("gdict_bsearch   BEFORE: %.1f ns/lookup\n", ns);
        }
        if (mode == "all" || mode == "after") {
            auto t0 = Clock::now();
            int64_t acc = 0;
            for (int r = 0; r < R; ++r)
                for (uint32_t i = 0; i < Q; ++i)
                    acc += gaku::gdict::kanji_branchless_find(ktable.data(), KCNT, queries[i]);
            auto t1 = Clock::now();
            sink += static_cast<uint64_t>(acc);
            double ns = std::chrono::duration<double, std::nano>(t1 - t0).count() / (static_cast<double>(R) * Q);
            std::printf("gdict_bsearch   AFTER : %.1f ns/lookup\n", ns);
        }
    }

    (void)sink;
    return 0;
}
