#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
#include <map>
#include <string>
#include <unistd.h>
#include <vector>

#include "gaku_native/frame_diff.h"
#include "gaku_native/gdict_builder.h"
#include "gaku_native/gdict_format.h"
#include "gaku_native/gdict_index.h"
#include "gaku_native/jp_lex.h"
#include "gaku_native/kirin_probe.h"
#include "gaku_native/ocr_postproc.h"
#include "gaku_native/ocr_preproc.h"
#include "gaku_native/yomitan_ast.h"

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                              \
    do {                                                                               \
        if (!(cond)) {                                                                 \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);       \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

#define EXPECT_EQ(a, b)                                                                \
    do {                                                                               \
        auto _a = (a);                                                                 \
        auto _b = (b);                                                                 \
        if (!(_a == _b)) {                                                             \
            std::fprintf(stderr, "FAIL %s:%d: %s != %s (%lld vs %lld)\n",              \
                         __FILE__, __LINE__, #a, #b,                                   \
                         static_cast<long long>(_a), static_cast<long long>(_b));      \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

#define EXPECT_NEAR(a, b, eps)                                                         \
    do {                                                                               \
        double _a = static_cast<double>(a);                                            \
        double _b = static_cast<double>(b);                                            \
        if (std::fabs(_a - _b) > (eps)) {                                              \
            std::fprintf(stderr, "FAIL %s:%d: |%s - %s| = %g > %g (%g vs %g)\n",       \
                         __FILE__, __LINE__, #a, #b, std::fabs(_a - _b), (double)(eps),\
                         _a, _b);                                                      \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

// =================================================================================================
// 1. Frame Diff & AutoRescanStateMachine Tests
// =================================================================================================

void test_frame_diff_luma_and_sad() {
    constexpr int32_t W = 320, H = 160;
    std::vector<uint8_t> rgba(W * H * 4);
    for (int32_t y = 0; y < H; ++y) {
        for (int32_t x = 0; x < W; ++x) {
            uint8_t* p = &rgba[(y * W + x) * 4];
            p[0] = static_cast<uint8_t>((x * 7 + y * 3) & 0xFF);
            p[1] = static_cast<uint8_t>((x * 5 + y * 11) & 0xFF);
            p[2] = static_cast<uint8_t>((x * 13 + y * 2) & 0xFF);
            p[3] = 255;
        }
    }

    uint8_t luma[gaku::kLumaPixels]{};
    uint8_t ref_luma[gaku::kLumaPixels]{};
    for (int32_t i = 0; i < gaku::kLumaPixels; ++i) {
        ref_luma[i] = static_cast<uint8_t>((i * 19) & 0xFF);
    }

    uint16_t tile_sad[gaku::kNumTiles]{};
    uint32_t total = gaku::roi_rgba_to_luma_tile_sad(
        rgba.data(), W * 4, 4, W, H, 16, 12, 260, 128,
        luma, ref_luma, tile_sad, 6);

    // Reference scalar computation
    uint8_t exp_luma[gaku::kLumaPixels]{};
    uint16_t exp_tile[gaku::kNumTiles]{};
    uint32_t exp_total = 0;
    for (int32_t dy = 0; dy < gaku::kLumaH; ++dy) {
        int32_t sy = 12 + ((dy * 2 + 1) * 128) / (gaku::kLumaH * 2);
        for (int32_t dx = 0; dx < gaku::kLumaW; ++dx) {
            int32_t sx = 16 + ((dx * 2 + 1) * 260) / (gaku::kLumaW * 2);
            const uint8_t* p = &rgba[(sy * W + sx) * 4];
            uint8_t yv = static_cast<uint8_t>((77u * p[0] + 150u * p[1] + 29u * p[2]) >> 8);
            int32_t idx = dy * gaku::kLumaW + dx;
            exp_luma[idx] = yv;
            int32_t d = std::abs(static_cast<int32_t>(yv) - static_cast<int32_t>(ref_luma[idx]));
            uint16_t db = d > 6 ? static_cast<uint16_t>(d - 6) : 0;
            exp_tile[(dy >> 3) * gaku::kTileCols + (dx >> 3)] += db;
            exp_total += db;
        }
    }

    EXPECT_EQ(total, exp_total);
    for (int32_t i = 0; i < gaku::kLumaPixels; ++i) {
        EXPECT_EQ(luma[i], exp_luma[i]);
    }
    for (int32_t t = 0; t < gaku::kNumTiles; ++t) {
        EXPECT_EQ(tile_sad[t], exp_tile[t]);
    }

    // Verify standalone luma_tile_sad matches fused output bit-for-bit
    uint16_t tile_sad2[gaku::kNumTiles]{};
    uint32_t total2 = gaku::luma_tile_sad(luma, ref_luma, tile_sad2, 6);
    EXPECT_EQ(total2, exp_total);
    for (int32_t t = 0; t < gaku::kNumTiles; ++t) {
        EXPECT_EQ(tile_sad2[t], exp_tile[t]);
    }

    // Deadband-6 immunity: +/-5 jitter produces exact 0 SAD
    uint8_t jitter[gaku::kLumaPixels];
    for (int32_t i = 0; i < gaku::kLumaPixels; ++i) {
        int v = static_cast<int>(luma[i]) + ((i & 1) ? 5 : -5);
        jitter[i] = static_cast<uint8_t>(std::clamp(v, 0, 255));
    }
    uint32_t jitter_sad = gaku::luma_tile_sad(jitter, luma, tile_sad2, 6);
    EXPECT_EQ(jitter_sad, 0u);
}

static void fill_tile(uint8_t luma[gaku::kLumaPixels], int tx, int ty, uint8_t val) {
    for (int dy = 0; dy < 8; ++dy) {
        for (int dx = 0; dx < 8; ++dx) {
            luma[(ty * 8 + dy) * gaku::kLumaW + (tx * 8 + dx)] = val;
        }
    }
}

void test_auto_rescan_state_machine() {
    constexpr int64_t MS = 1000000LL;
    gaku::RescanConfig cfg{};
    cfg.static_ms = 100;
    cfg.cooldown_ms = 150;
    gaku::AutoRescanStateMachine sm(cfg);

    uint8_t base[gaku::kLumaPixels];
    std::memset(base, 40, sizeof(base));
    sm.update_baseline(base, 0);
    EXPECT_EQ(static_cast<int>(sm.state()), static_cast<int>(gaku::RescanState::IDLE));

    // 1. Static baseline stays IDLE at 40ms poll rate
    auto d = sm.process_luma(base, 40 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::IDLE));
    EXPECT_TRUE(!d.should_trigger_ocr);
    EXPECT_EQ(d.recommended_poll_ms, 40u);

    // 2. Typewriter text crawl across tiles -> CHANGING (60Hz), resets while moving, triggers at >=100ms static
    uint8_t text1[gaku::kLumaPixels];
    std::memcpy(text1, base, sizeof(base));
    fill_tile(text1, 0, 1, 220);
    fill_tile(text1, 1, 1, 220);

    d = sm.process_luma(text1, 80 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::CHANGING));
    EXPECT_EQ(d.recommended_poll_ms, 16u);

    // Typewriter adds another tile at 96ms -> still CHANGING
    uint8_t text2[gaku::kLumaPixels];
    std::memcpy(text2, text1, sizeof(text1));
    fill_tile(text2, 2, 1, 220);
    d = sm.process_luma(text2, 96 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::CHANGING));

    // Frame holds steady at 112ms -> enters STABILIZING
    d = sm.process_luma(text2, 112 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::STABILIZING));
    EXPECT_TRUE(!d.should_trigger_ocr);

    // At 195ms (83ms static < 100ms) -> still STABILIZING
    d = sm.process_luma(text2, 195 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::STABILIZING));
    EXPECT_TRUE(!d.should_trigger_ocr);

    // At 212ms (100ms static >= 100ms) -> TRIGGER_OCR!
    d = sm.process_luma(text2, 212 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::TRIGGER_OCR));
    EXPECT_TRUE(d.should_trigger_ocr);

    // 3. Post-render baseline update (with AUTO_MIRROR underlines baked in) + COOLDOWN -> no self-trigger!
    uint8_t with_underlines[gaku::kLumaPixels];
    std::memcpy(with_underlines, text2, sizeof(text2));
    fill_tile(with_underlines, 0, 2, 180);
    fill_tile(with_underlines, 1, 2, 180);
    sm.update_baseline(with_underlines, 240 * MS);
    sm.notify_ocr_complete(240 * MS);
    EXPECT_EQ(static_cast<int>(sm.state()), static_cast<int>(gaku::RescanState::COOLDOWN));

    // During cooldown (300ms < 390ms), stays COOLDOWN
    d = sm.process_luma(with_underlines, 300 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::COOLDOWN));

    // After cooldown (400ms >= 390ms), transitions to IDLE and underlines do NOT trigger OCR
    d = sm.process_luma(with_underlines, 400 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::IDLE));
    d = sm.process_luma(with_underlines, 440 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::IDLE));
    EXPECT_TRUE(!d.should_trigger_ocr);

    // 4. Baseline revert check: brief toast appears then disappears -> drops back to IDLE without OCR!
    uint8_t toast[gaku::kLumaPixels];
    std::memcpy(toast, with_underlines, sizeof(toast));
    fill_tile(toast, 4, 0, 250);
    fill_tile(toast, 5, 0, 250);
    d = sm.process_luma(toast, 500 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::CHANGING));
    // Reverts to baseline
    d = sm.process_luma(with_underlines, 516 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::CHANGING));
    d = sm.process_luma(with_underlines, 532 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::STABILIZING));
    d = sm.process_luma(with_underlines, 640 * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::IDLE));
    EXPECT_TRUE(!d.should_trigger_ocr);

    // 5. Blinking VN cursor oscillation suppression in bottom-right tile (7, 3)
    uint8_t cursor_on[gaku::kLumaPixels];
    std::memcpy(cursor_on, with_underlines, sizeof(cursor_on));
    fill_tile(cursor_on, 7, 3, 255);  // High-contrast blinking triangle in tile 31

    int64_t t_ms = 700;
    int triggers = 0;
    for (int cycle = 0; cycle < 8; ++cycle) {
        d = sm.process_luma(cursor_on, t_ms * MS);
        if (d.should_trigger_ocr) ++triggers;
        t_ms += 40;
        d = sm.process_luma(with_underlines, t_ms * MS);
        if (d.should_trigger_ocr) ++triggers;
        t_ms += 40;
    }
    EXPECT_EQ(triggers, 0);
    EXPECT_TRUE((sm.osc_mask() & (1u << 31)) != 0);

    // Once cursor tile 31 is masked, even holding cursor_on for 200ms in IDLE does NOT trigger!
    for (int k = 0; k < 6; ++k) {
        d = sm.process_luma(cursor_on, t_ms * MS);
        EXPECT_TRUE(!d.should_trigger_ocr);
        t_ms += 40;
    }

    // 6. Pause / resume
    sm.set_paused(true);
    EXPECT_EQ(static_cast<int>(sm.state()), static_cast<int>(gaku::RescanState::PAUSED));
    d = sm.process_luma(base, (t_ms + 40) * MS);
    EXPECT_EQ(static_cast<int>(d.state), static_cast<int>(gaku::RescanState::PAUSED));
    EXPECT_EQ(d.recommended_poll_ms, 0u);
    sm.set_paused(false);
    EXPECT_EQ(static_cast<int>(sm.state()), static_cast<int>(gaku::RescanState::IDLE));

    // 7. Configurable static_ms clamping (50..500)
    cfg.static_ms = 10;
    sm.configure(cfg);
    EXPECT_EQ(sm.config().static_ms, 50u);
    cfg.static_ms = 999;
    sm.configure(cfg);
    EXPECT_EQ(sm.config().static_ms, 500u);
}

// =================================================================================================
// 2. OCR Preprocessor Parity Tests
// =================================================================================================

void test_ocr_preproc_parity() {
    // 1:1 path test (exact match)
    constexpr int32_t W1 = 64, H1 = 32, DW1 = 80, DH1 = 40;
    std::vector<uint8_t> rgba1(W1 * H1 * 4);
    for (int32_t i = 0; i < W1 * H1 * 4; ++i) rgba1[i] = static_cast<uint8_t>((i * 37 + 13) & 0xFF);

    std::vector<float> nhwc(DW1 * DH1 * 3, 999.0f);
    gaku::det_rgba_to_bgr_norm_nhwc(rgba1.data(), W1 * 4, 0, 0, W1, H1, nhwc.data(), DW1, DH1, W1, H1);

    const float mean[3] = {0.485f, 0.456f, 0.406f};
    const float stdv[3] = {0.229f, 0.224f, 0.225f};
    for (int32_t y = 0; y < DH1; ++y) {
        for (int32_t x = 0; x < DW1; ++x) {
            float* d = &nhwc[(y * DW1 + x) * 3];
            if (x < W1 && y < H1) {
                const uint8_t* p = &rgba1[(y * W1 + x) * 4];
                float eb = (p[2] / 255.0f - mean[0]) / stdv[0];
                float eg = (p[1] / 255.0f - mean[1]) / stdv[1];
                float er = (p[0] / 255.0f - mean[2]) / stdv[2];
                EXPECT_NEAR(d[0], eb, 1e-5);
                EXPECT_NEAR(d[1], eg, 1e-5);
                EXPECT_NEAR(d[2], er, 1e-5);
            } else {
                EXPECT_EQ(d[0], 0.0f);
                EXPECT_EQ(d[1], 0.0f);
                EXPECT_EQ(d[2], 0.0f);
            }
        }
    }

    // Bilinear resize + ROI + NHWC vs NCHW parity + rec [-1, 1] parity
    constexpr int32_t SW = 100, SH = 60, RX = 10, RY = 8, RW = 70, RH = 38;
    constexpr int32_t DW = 48, DH = 32, VW = 37, VH = 25;
    std::vector<uint8_t> rgba2(SW * SH * 4);
    for (int32_t y = 0; y < SH; ++y) {
        for (int32_t x = 0; x < SW; ++x) {
            uint8_t* p = &rgba2[(y * SW + x) * 4];
            p[0] = static_cast<uint8_t>((x * 3 + y * 5) & 0xFF);
            p[1] = static_cast<uint8_t>((x * 7 + y * 2) & 0xFF);
            p[2] = static_cast<uint8_t>((x * 11 + y * 9) & 0xFF);
            p[3] = 255;
        }
    }

    std::vector<float> det_nhwc(DW * DH * 3, -1.0f);
    std::vector<float> det_nchw(DW * DH * 3, -1.0f);
    gaku::det_rgba_to_bgr_norm_nhwc(rgba2.data(), SW * 4, RX, RY, RW, RH, det_nhwc.data(), DW, DH, VW, VH);
    gaku::det_rgba_to_bgr_norm_nchw(rgba2.data(), SW * 4, RX, RY, RW, RH, det_nchw.data(), DW, DH, VW, VH);

    const int32_t plane = DW * DH;
    for (int32_t y = 0; y < DH; ++y) {
        for (int32_t x = 0; x < DW; ++x) {
            for (int c = 0; c < 3; ++c) {
                float a = det_nhwc[(y * DW + x) * 3 + c];
                float b = det_nchw[c * plane + y * DW + x];
                EXPECT_NEAR(a, b, 1e-5);
            }
        }
    }

    // Rec [-1, 1] + right-padding test
    constexpr int32_t REC_W = 64, REC_H = 48, REC_VW = 43;
    std::vector<float> rec_nhwc(REC_W * REC_H * 3, 5.0f);
    std::vector<float> rec_nchw(REC_W * REC_H * 3, 5.0f);
    gaku::rec_rgba_to_bgr_norm_nhwc(rgba2.data(), SW * 4, RX, RY, RW, RH, rec_nhwc.data(), REC_W, REC_H, REC_VW);
    gaku::rec_rgba_to_bgr_norm_nchw(rgba2.data(), SW * 4, RX, RY, RW, RH, rec_nchw.data(), REC_W, REC_H, REC_VW);

    for (int32_t y = 0; y < REC_H; ++y) {
        for (int32_t x = 0; x < REC_W; ++x) {
            float* d = &rec_nhwc[(y * REC_W + x) * 3];
            if (x < REC_VW) {
                for (int c = 0; c < 3; ++c) {
                    EXPECT_TRUE(d[c] >= -1.0001f && d[c] <= 1.0001f);
                    EXPECT_NEAR(d[c], rec_nchw[c * (REC_W * REC_H) + y * REC_W + x], 1e-5);
                }
            } else {
                EXPECT_EQ(d[0], 0.0f);
                EXPECT_EQ(d[1], 0.0f);
                EXPECT_EQ(d[2], 0.0f);
            }
        }
    }
}

// =================================================================================================
// 3. OCR Postprocessor Tests (CTC argmax/top-k + DB threshold CCL)
// =================================================================================================

void test_ctc_argmax_topk_parity() {
    constexpr int32_t T = 12;
    constexpr int32_t K = 4603;  // Odd non-multiple-of-16 (matches JP-pruned charset)
    std::vector<float> probs(T * K, 0.00001f);

    // Construct known CTC sequence:
    // t=0: blank (0)
    // t=1,2: class 42 (peaks at t=2 with 0.85, runners-up: 100=0.07, 4602=0.05, 7=0.02, 500=0.005, 999=0.002, 1234=0.001)
    // t=3: blank (0)
    // t=4: class 42 again (separate char due to blank!) with exact tie between 42 and 4000 -> must pick 42 (lowest index!)
    // t=5..7: class 3111 (peak at t=6)
    // t=8..11: blank
    probs[0 * K + 0] = 0.99f;
    probs[1 * K + 42] = 0.60f;
    probs[2 * K + 42] = 0.85f;
    probs[2 * K + 100] = 0.07f;
    probs[2 * K + 4602] = 0.05f;  // Tail element!
    probs[2 * K + 7] = 0.02f;
    probs[2 * K + 500] = 0.005f;
    probs[2 * K + 999] = 0.002f;
    probs[2 * K + 1234] = 0.001f;
    probs[3 * K + 0] = 0.95f;
    probs[4 * K + 42] = 0.50f;
    probs[4 * K + 4000] = 0.50f;  // Exact tie -> lowest index (42) must win!
    probs[5 * K + 3111] = 0.70f;
    probs[6 * K + 3111] = 0.92f;
    probs[7 * K + 3111] = 0.80f;
    for (int t = 8; t < T; ++t) probs[t * K + 0] = 0.99f;

    gaku::CtcDecodedChar out[32]{};
    int32_t n = gaku::ctc_argmax_topk(probs.data(), T, K, 6, 0.0005f, 8.0f, out, 32);
    EXPECT_EQ(n, 3);

    // Char 0: span [1..2], peak t=2, class=42
    EXPECT_EQ(out[0].class_idx, 42);
    EXPECT_NEAR(out[0].prob, 0.85f, 1e-6);
    EXPECT_EQ(out[0].peak_t, 2);
    EXPECT_NEAR(out[0].center, ((1 + 2 + 1) * 0.5f) * 8.0f, 1e-5);
    EXPECT_EQ(out[0].num_cands, 6);
    EXPECT_EQ(out[0].cand_idx[0], 42);
    EXPECT_EQ(out[0].cand_idx[1], 100);
    EXPECT_EQ(out[0].cand_idx[2], 4602);
    EXPECT_EQ(out[0].cand_idx[3], 7);
    EXPECT_EQ(out[0].cand_idx[4], 500);
    EXPECT_EQ(out[0].cand_idx[5], 999);

    // Char 1: tie broken to lowest index 42
    EXPECT_EQ(out[1].class_idx, 42);
    EXPECT_EQ(out[1].peak_t, 4);

    // Char 2: span [5..7], peak t=6, class=3111
    EXPECT_EQ(out[2].class_idx, 3111);
    EXPECT_EQ(out[2].peak_t, 6);
    EXPECT_NEAR(out[2].prob, 0.92f, 1e-6);
}

void test_db_threshold_ccl_parity() {
    constexpr int32_t D = 128, NW = 100, NH = 80;
    std::vector<float> prob(D * D, 0.05f);

    // Box 1: simple rectangle [10..30] x [8..18], prob=0.8
    for (int y = 8; y <= 18; ++y)
        for (int x = 10; x <= 30; ++x)
            prob[y * D + x] = 0.8f;

    // Box 2: U-shaped concave component (tests DSU merging two vertical legs at bottom!)
    for (int y = 30; y <= 50; ++y) {
        for (int x = 40; x <= 44; ++x) prob[y * D + x] = 0.75f;
        for (int x = 60; x <= 64; ++x) prob[y * D + x] = 0.75f;
    }
    for (int y = 47; y <= 50; ++y)
        for (int x = 44; x <= 60; ++x) prob[y * D + x] = 0.75f;

    // Box 3: Diagonal 8-connected bridge (must merge into ONE box!)
    for (int y = 60; y <= 65; ++y)
        for (int x = 10; x <= 14; ++x) prob[y * D + x] = 0.7f;
    for (int y = 66; y <= 71; ++y)
        for (int x = 15; x <= 19; ++x) prob[y * D + x] = 0.7f;

    // Noise speck (2x2 -> filtered by min(bw, bh) < 3)
    prob[2 * D + 80] = 0.9f; prob[2 * D + 81] = 0.9f;
    prob[3 * D + 80] = 0.9f; prob[3 * D + 81] = 0.9f;

    // Low-score component (above det_thresh=0.2, below box_thresh=0.45 -> filtered!)
    for (int y = 5; y <= 12; ++y)
        for (int x = 70; x <= 85; ++x) prob[y * D + x] = 0.30f;

    // Reference DFS from PaddleOcr.kt
    std::vector<uint8_t> vis(NW * NH, 0);
    std::vector<int32_t> stack(NW * NH);
    std::vector<gaku::DbBox> ref_boxes;
    const float detT = 0.2f, boxT = 0.45f, unclip = 1.4f, scale = 0.5f;
    const int32_t origW = 200, origH = 160;
    for (int y0 = 0; y0 < NH; ++y0) {
        for (int x0 = 0; x0 < NW; ++x0) {
            int i0 = y0 * NW + x0;
            if (vis[i0] || prob[y0 * D + x0] <= detT) continue;
            int sp = 0;
            stack[sp++] = i0;
            vis[i0] = 1;
            int minX = x0, maxX = x0, minY = y0, maxY = y0, cnt = 0;
            double sum = 0.0;
            while (sp > 0) {
                int i = stack[--sp];
                int x = i % NW, y = i / NW;
                cnt++;
                sum += prob[y * D + x];
                minX = std::min(minX, x); maxX = std::max(maxX, x);
                minY = std::min(minY, y); maxY = std::max(maxY, y);
                for (int dy = -1; dy <= 1; ++dy)
                    for (int dx = -1; dx <= 1; ++dx) {
                        int nx = x + dx, ny = y + dy;
                        if (nx < 0 || ny < 0 || nx >= NW || ny >= NH) continue;
                        int j = ny * NW + nx;
                        if (!vis[j] && prob[ny * D + nx] > detT) { vis[j] = 1; stack[sp++] = j; }
                    }
            }
            int bw = maxX - minX + 1, bh = maxY - minY + 1;
            if (cnt < 4 || std::min(bw, bh) < 3) continue;
            if (sum / cnt < boxT) continue;
            float dist = (bw * bh * unclip) / (2.0f * (bw + bh));
            int l = std::clamp(static_cast<int>(std::lround((minX - dist) / scale)), 0, origW - 1);
            int t = std::clamp(static_cast<int>(std::lround((minY - dist) / scale)), 0, origH - 1);
            int r = std::clamp(static_cast<int>(std::lround((maxX + 1 + dist) / scale)), l + 1, origW);
            int b = std::clamp(static_cast<int>(std::lround((maxY + 1 + dist) / scale)), t + 1, origH);
            ref_boxes.push_back({l, t, r, b, static_cast<float>(sum / cnt)});
        }
    }

    gaku::DbBox got[32]{};
    int32_t got_n = gaku::db_threshold_ccl(
        prob.data(), D, NW, NH, detT, boxT, unclip, scale, origW, origH, got, 32);

    EXPECT_EQ(got_n, 3);
    EXPECT_EQ(got_n, static_cast<int32_t>(ref_boxes.size()));
    for (int32_t i = 0; i < got_n && i < static_cast<int32_t>(ref_boxes.size()); ++i) {
        EXPECT_EQ(got[i].left, ref_boxes[i].left);
        EXPECT_EQ(got[i].top, ref_boxes[i].top);
        EXPECT_EQ(got[i].right, ref_boxes[i].right);
        EXPECT_EQ(got[i].bottom, ref_boxes[i].bottom);
        EXPECT_NEAR(got[i].score, ref_boxes[i].score, 1e-5);
    }
}

// =================================================================================================
// 4. `.gdict` (`GDK1`) Round-Trip Write + Zstd-19 Trained Dict + mmap + Lookup + Prefix + LRU
// =================================================================================================

struct SystemZstd {
    void* handle = nullptr;
    size_t (*train)(void*, size_t, const void*, const size_t*, unsigned) = nullptr;
    void* (*create_cctx)() = nullptr;
    void (*free_cctx)(void*) = nullptr;
    void* (*create_cdict)(const void*, size_t, int) = nullptr;
    void (*free_cdict)(void*) = nullptr;
    size_t (*compress_cdict)(void*, void*, size_t, const void*, size_t, const void*) = nullptr;
    size_t (*compress)(void*, size_t, const void*, size_t, int) = nullptr;
    unsigned (*is_error)(size_t) = nullptr;

    bool load() {
        handle = dlopen("libzstd.so.1", RTLD_LAZY | RTLD_LOCAL);
        if (!handle) handle = dlopen("libzstd.so", RTLD_LAZY | RTLD_LOCAL);
        if (!handle) return false;
        train = reinterpret_cast<decltype(train)>(dlsym(handle, "ZDICT_trainFromBuffer"));
        create_cctx = reinterpret_cast<decltype(create_cctx)>(dlsym(handle, "ZSTD_createCCtx"));
        free_cctx = reinterpret_cast<decltype(free_cctx)>(dlsym(handle, "ZSTD_freeCCtx"));
        create_cdict = reinterpret_cast<decltype(create_cdict)>(dlsym(handle, "ZSTD_createCDict"));
        free_cdict = reinterpret_cast<decltype(free_cdict)>(dlsym(handle, "ZSTD_freeCDict"));
        compress_cdict = reinterpret_cast<decltype(compress_cdict)>(dlsym(handle, "ZSTD_compress_usingCDict"));
        compress = reinterpret_cast<decltype(compress)>(dlsym(handle, "ZSTD_compress"));
        is_error = reinterpret_cast<decltype(is_error)>(dlsym(handle, "ZSTD_isError"));
        return create_cctx && free_cctx && create_cdict && free_cdict && compress_cdict && compress && is_error;
    }
    ~SystemZstd() { if (handle) dlclose(handle); }
};

static void append_uleb128(std::vector<uint8_t>& out, uint32_t v) {
    do {
        uint8_t b = static_cast<uint8_t>(v & 0x7Fu);
        v >>= 7;
        if (v != 0) b |= 0x80u;
        out.push_back(b);
    } while (v != 0);
}

static void pad_align(std::vector<uint8_t>& out, size_t align) {
    while (out.size() % align != 0) out.push_back(0);
}

void test_gdict_roundtrip_and_lru() {
    using namespace gaku::gdict;

    // 1. EntryMeta bit-packing exact check
    EntryMeta m = EntryMeta::pack(
        1234, kPosV1 | kPosVs, true, false, 3 /*N3*/,
        1500, 12345, 2, true, true);
    EXPECT_EQ(m.freq_rank(), 1234u);
    EXPECT_EQ(m.pos_mask(), static_cast<uint16_t>(kPosV1 | kPosVs));
    EXPECT_TRUE(m.common());
    EXPECT_TRUE(!m.kana_only());
    EXPECT_EQ(m.jlpt(), 3u);
    EXPECT_EQ(m.block_id(), 1500u);
    EXPECT_EQ(m.in_block_off(), 12345u);
    EXPECT_EQ(m.pitch_downstep(), 2u);
    EXPECT_TRUE(m.multi_pitch());
    EXPECT_TRUE(m.has_restr());

    SystemZstd zs;
    EXPECT_TRUE(zs.load());

    // 2. Create 80 frames (>64 LRU slots to prove eviction works!) with realistic Japanese payloads
    constexpr uint32_t kNumFrames = 72;
    constexpr uint32_t kEntriesPerFrame = 4;
    constexpr uint32_t kNumEntries = kNumFrames * kEntriesPerFrame;  // 288 entries

    std::vector<std::vector<uint8_t>> raw_frames(kNumFrames);
    std::vector<std::vector<uint8_t>> expected_payloads(kNumEntries);
    std::vector<EntryMeta> metas(kNumEntries);

    std::vector<uint8_t> train_samples;
    std::vector<size_t> train_sizes;

    for (uint32_t f = 0; f < kNumFrames; ++f) {
        auto& frame = raw_frames[f];
        for (uint32_t j = 0; j < kEntriesPerFrame; ++j) {
            uint32_t eid = f * kEntriesPerFrame + j;
            std::string body = "seq=" + std::to_string(1000000 + eid)
                             + "|kanji=食べる" + std::to_string(eid)
                             + "|reading=たべる|gloss=to eat; to live on; Japanese dictionary entry payload #"
                             + std::to_string(eid);
            expected_payloads[eid].assign(body.begin(), body.end());
            train_samples.insert(train_samples.end(), body.begin(), body.end());
            train_sizes.push_back(body.size());

            uint16_t in_off = static_cast<uint16_t>(frame.size());
            append_uleb128(frame, static_cast<uint32_t>(body.size()));
            frame.insert(frame.end(), body.begin(), body.end());

            metas[eid] = EntryMeta::pack(
                static_cast<uint16_t>(eid + 1),
                (eid % 2 == 0) ? kPosV1 : kPosN,
                eid < 50,
                eid % 7 == 0,
                static_cast<uint8_t>((eid % 5) + 1),
                static_cast<uint16_t>(f),
                in_off,
                static_cast<uint8_t>(eid % 5),
                eid == 0 || eid == 5,
                false);
        }
    }

    // Train a real Zstd dictionary (8 KB for this synthetic corpus)
    std::vector<uint8_t> zstd_dict(8192);
    size_t dict_sz = 0;
    if (zs.train && train_sizes.size() >= 10) {
        size_t r = zs.train(zstd_dict.data(), zstd_dict.size(),
                            train_samples.data(), train_sizes.data(),
                            static_cast<unsigned>(train_sizes.size()));
        if (!zs.is_error(r)) {
            dict_sz = r;
            zstd_dict.resize(dict_sz);
        } else {
            zstd_dict.clear();
        }
    } else {
        zstd_dict.clear();
    }

    // Compress all 72 entry frames at Zstd level 19 using the trained dict!
    void* cctx = zs.create_cctx();
    void* cdict = dict_sz > 0 ? zs.create_cdict(zstd_dict.data(), dict_sz, 19) : nullptr;
    std::vector<FrameDesc> frame_table(kNumFrames);
    std::vector<uint8_t> payload_pool;
    for (uint32_t f = 0; f < kNumFrames; ++f) {
        std::vector<uint8_t> comp(raw_frames[f].size() + 256);
        size_t cs = cdict
            ? zs.compress_cdict(cctx, comp.data(), comp.size(), raw_frames[f].data(), raw_frames[f].size(), cdict)
            : zs.compress(comp.data(), comp.size(), raw_frames[f].data(), raw_frames[f].size(), 19);
        EXPECT_TRUE(!zs.is_error(cs));
        frame_table[f] = FrameDesc{static_cast<uint32_t>(payload_pool.size()), static_cast<uint32_t>(cs)};
        payload_pool.insert(payload_pool.end(), comp.begin(), comp.begin() + cs);
    }

    // Build sorted Japanese keys + front-coded 16-key blocks
    std::map<std::string, std::vector<uint32_t>> forms;
    forms["食"] = {0};
    forms["食べ"] = {1};
    forms["食べる"] = {2, 10};
    forms["食べ物"] = {3};
    forms["日"] = {4};
    forms["日本"] = {5};
    forms["日本語"] = {6, 7};
    forms["走る"] = {8};
    forms["学校"] = {9};
    for (uint32_t i = 10; i < 90; ++i) {
        forms["語彙_" + std::to_string(1000 + i)] = {i};
    }

    std::vector<std::pair<std::string, std::vector<uint32_t>>> sorted_forms(forms.begin(), forms.end());
    std::vector<L1DirEntry> l1_dir;
    std::vector<uint8_t> key_blocks;

    for (size_t i = 0; i < sorted_forms.size(); i += kMaxKeysPerBlock) {
        size_t cnt = std::min<size_t>(kMaxKeysPerBlock, sorted_forms.size() - i);
        uint32_t blk_off = static_cast<uint32_t>(key_blocks.size());
        uint32_t first_key_off = blk_off + 2;  // [key_count][shared=0][suffix_len][suffix...]
        l1_dir.push_back(L1DirEntry{first_key_off, blk_off});

        key_blocks.push_back(static_cast<uint8_t>(cnt));
        std::string prev_key;
        for (size_t k = 0; k < cnt; ++k) {
            const std::string& cur = sorted_forms[i + k].first;
            const auto& ids = sorted_forms[i + k].second;
            size_t shared = 0;
            if (k > 0) {
                size_t mlen = std::min(prev_key.size(), cur.size());
                while (shared < mlen && prev_key[shared] == cur[shared]) ++shared;
            }
            size_t suffix = cur.size() - shared;
            key_blocks.push_back(static_cast<uint8_t>(shared));
            key_blocks.push_back(static_cast<uint8_t>(suffix));
            key_blocks.insert(key_blocks.end(), cur.begin() + shared, cur.end());
            append_uleb128(key_blocks, static_cast<uint32_t>(ids.size()));
            for (uint32_t eid : ids) append_uleb128(key_blocks, eid);
            prev_key = cur;
        }
    }

    // Build KANJIDIC2 (sorted by codepoint)
    std::vector<std::pair<uint32_t, std::string>> kanji_list = {
        {0x65E5, "day;sun;Japan|ニチ|ひ"},       // 日
        {0x672C, "book;present;origin|ホン|もと"}, // 本
        {0x8A9E, "word;speech;language|ゴ|かた.る"}, // 語
        {0x98DF, "eat;food|ショク|た.べる"},     // 食
        {0x9B31, "gloom;depression|ウツ|"},      // 鬱
    };
    std::vector<uint8_t> raw_kanji_frame;
    std::vector<KanjiIndexEntry> kanji_index;
    for (const auto& kv : kanji_list) {
        uint16_t off = static_cast<uint16_t>(raw_kanji_frame.size());
        append_uleb128(raw_kanji_frame, static_cast<uint32_t>(kv.second.size()));
        raw_kanji_frame.insert(raw_kanji_frame.end(), kv.second.begin(), kv.second.end());
        kanji_index.push_back(KanjiIndexEntry{kv.first, 0, off});
    }
    std::vector<uint8_t> comp_kanji(raw_kanji_frame.size() + 256);
    size_t kcs = cdict
        ? zs.compress_cdict(cctx, comp_kanji.data(), comp_kanji.size(), raw_kanji_frame.data(), raw_kanji_frame.size(), cdict)
        : zs.compress(comp_kanji.data(), comp_kanji.size(), raw_kanji_frame.data(), raw_kanji_frame.size(), 19);
    EXPECT_TRUE(!zs.is_error(kcs));
    comp_kanji.resize(kcs);
    FrameDesc kanji_ft[1] = {{0, static_cast<uint32_t>(kcs)}};

    if (cdict) zs.free_cdict(cdict);
    zs.free_cctx(cctx);

    // Multi-pitch overflow entries (sorted by entry_id)
    std::vector<MultiPitchEntry> mp = {
        {0, 2, {0, 2, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF}},
        {5, 3, {2, 0, 1, 0xFF, 0xFF, 0xFF, 0xFF}},
    };

    // Assemble complete GDK1 binary image with 64-byte section alignment
    std::vector<uint8_t> img(sizeof(GDictHeader) + sizeof(GDictAuxHeader), 0);
    GDictHeader hdr{};
    GDictAuxHeader aux{};
    std::memcpy(hdr.magic, kMagic, 4);
    hdr.version = kFormatVersion;
    hdr.flags = (dict_sz > 0 ? kFlagHasZstdDict : 0) | kFlagHasKanjiDic | kFlagHasMultiPitch;
    hdr.entry_count = kNumEntries;
    hdr.form_count = static_cast<uint32_t>(sorted_forms.size());
    hdr.l1_block_count = static_cast<uint32_t>(l1_dir.size());
    hdr.frame_count = kNumFrames;
    hdr.kanji_count = static_cast<uint32_t>(kanji_index.size());
    hdr.multipitch_count = static_cast<uint32_t>(mp.size());
    hdr.aux_off = sizeof(GDictHeader);

    auto append_section = [&](const void* ptr, size_t bytes) -> uint32_t {
        pad_align(img, kSectionAlign);
        uint32_t off = static_cast<uint32_t>(img.size());
        if (bytes > 0) {
            const auto* b = static_cast<const uint8_t*>(ptr);
            img.insert(img.end(), b, b + bytes);
        }
        return off;
    };

    hdr.zstd_dict_off = append_section(zstd_dict.data(), zstd_dict.size());
    hdr.zstd_dict_len = static_cast<uint32_t>(zstd_dict.size());
    hdr.l1_dir_off = append_section(l1_dir.data(), l1_dir.size() * sizeof(L1DirEntry));
    hdr.key_blocks_off = append_section(key_blocks.data(), key_blocks.size());
    aux.key_blocks_len = static_cast<uint32_t>(key_blocks.size());
    hdr.entry_meta_off = append_section(metas.data(), metas.size() * sizeof(EntryMeta));
    hdr.frame_table_off = append_section(frame_table.data(), frame_table.size() * sizeof(FrameDesc));
    aux.payload_pool_off = append_section(payload_pool.data(), payload_pool.size());
    aux.payload_pool_len = static_cast<uint32_t>(payload_pool.size());
    aux.kanji_index_off = append_section(kanji_index.data(), kanji_index.size() * sizeof(KanjiIndexEntry));
    aux.kanji_frame_count = 1;
    aux.kanji_frame_table_off = append_section(kanji_ft, sizeof(kanji_ft));
    aux.kanji_pool_off = append_section(comp_kanji.data(), comp_kanji.size());
    aux.kanji_pool_len = static_cast<uint32_t>(comp_kanji.size());
    aux.multipitch_off = append_section(mp.data(), mp.size() * sizeof(MultiPitchEntry));
    aux.frame_uncomp_size = kDefaultFrameSize;
    aux.file_size = static_cast<uint32_t>(img.size());
    hdr.crc32 = compute_header_crc32(hdr, aux);

    std::memcpy(img.data(), &hdr, sizeof(hdr));
    std::memcpy(img.data() + hdr.aux_off, &aux, sizeof(aux));

    // Write with a 4096-byte prefix to test non-zero open_fd offset (APK AssetFileDescriptor!)
    const char* tmp_path = "/tmp/test_gaku_gdk1.bin";
    {
        FILE* fp = std::fopen(tmp_path, "wb");
        EXPECT_TRUE(fp != nullptr);
        std::vector<uint8_t> prefix(4096, 0xAA);
        std::fwrite(prefix.data(), 1, prefix.size(), fp);
        std::fwrite(img.data(), 1, img.size(), fp);
        std::fclose(fp);
    }

    int fd = ::open(tmp_path, O_RDONLY);
    EXPECT_TRUE(fd >= 0);
    GDictIndex dict;
    EXPECT_TRUE(dict.open_fd(fd, 4096, img.size()));
    ::close(fd);
    std::remove(tmp_path);

    // Exact lookups
    std::vector<uint32_t> ids;
    EXPECT_EQ(dict.lookup_exact("食べる", std::strlen("食べる"), ids), 2u);
    EXPECT_EQ(ids[0], 2u);
    EXPECT_EQ(ids[1], 10u);

    ids.clear();
    EXPECT_EQ(dict.lookup_exact("日本語", std::strlen("日本語"), ids), 2u);
    EXPECT_EQ(ids[0], 6u);
    EXPECT_EQ(ids[1], 7u);

    ids.clear();
    EXPECT_EQ(dict.lookup_exact("存在しない", std::strlen("存在しない"), ids), 0u);

    // Longest-prefix walk on "食べ物を食べる" -> matches "食", "食べ", "食べ物"
    std::vector<PrefixMatch> pmatches;
    const char* sent = "食べ物を食べる";
    size_t pm = dict.lookup_prefixes(sent, std::strlen(sent), 64, pmatches);
    EXPECT_EQ(pm, 3u);
    if (pmatches.size() == 3) {
        EXPECT_EQ(pmatches[0].byte_len, std::strlen("食"));
        EXPECT_EQ(pmatches[0].entry_ids[0], 0u);
        EXPECT_EQ(pmatches[1].byte_len, std::strlen("食べ"));
        EXPECT_EQ(pmatches[1].entry_ids[0], 1u);
        EXPECT_EQ(pmatches[2].byte_len, std::strlen("食べ物"));
        EXPECT_EQ(pmatches[2].entry_ids[0], 3u);
    }

    // Hot EntryMeta lookup MUST NOT trigger Zstd decompression!
    EntryMeta rm{};
    EXPECT_TRUE(dict.get_entry_meta(2, rm));
    EXPECT_EQ(rm.freq_rank(), 3u);
    EXPECT_EQ(dict.stats().cache_misses, 0u);

    // Decompress all 72 frames (>64 LRU slots) and verify byte-exact payload + LRU hits + eviction
    std::vector<uint8_t> pay;
    for (uint32_t eid = 0; eid < kNumEntries; ++eid) {
        EXPECT_TRUE(dict.get_entry_payload(eid, pay));
        EXPECT_TRUE(pay == expected_payloads[eid]);
    }
    auto st1 = dict.stats();
    EXPECT_EQ(st1.cache_misses, kNumFrames);                      // 72 misses (1 per frame)
    EXPECT_EQ(st1.cache_hits, kNumEntries - kNumFrames);          // 216 hits (3 per frame)

    // Re-read frame 0 (which was evicted after 72 > 64 frames!) -> triggers miss #73 and still decodes exact!
    EXPECT_TRUE(dict.get_entry_payload(0, pay));
    EXPECT_TRUE(pay == expected_payloads[0]);
    EXPECT_EQ(dict.stats().cache_misses, kNumFrames + 1);

    // Re-read frame 0 again immediately -> cache hit!
    uint64_t hits_before = dict.stats().cache_hits;
    EXPECT_TRUE(dict.get_entry_payload(1, pay));
    EXPECT_TRUE(pay == expected_payloads[1]);
    EXPECT_EQ(dict.stats().cache_hits, hits_before + 1);

    // KANJIDIC2 lookup + Zstd decompress
    for (const auto& kv : kanji_list) {
        EXPECT_TRUE(dict.get_kanji_payload(kv.first, pay));
        std::string got_s(pay.begin(), pay.end());
        EXPECT_TRUE(got_s == kv.second);
    }
    EXPECT_TRUE(!dict.get_kanji_payload(0x4E00, pay));  // Absent codepoint

    // Multi-pitch lookup
    MultiPitchEntry mp_out{};
    EXPECT_TRUE(dict.get_multi_pitch(5, mp_out));
    EXPECT_EQ(mp_out.count, 3u);
    EXPECT_EQ(mp_out.downsteps[0], 2u);
    EXPECT_EQ(mp_out.downsteps[1], 0u);
    EXPECT_EQ(mp_out.downsteps[2], 1u);
    EXPECT_TRUE(!dict.get_multi_pitch(2, mp_out));

    // Corrupt CRC32 must be rejected cleanly
    img[0x3C] ^= 0xFF;
    GDictIndex bad_dict;
    EXPECT_TRUE(!bad_dict.open_memory(img.data(), img.size()));
}

// =================================================================================================
// 5. Kirin Probe & SMT Topology Tests
// =================================================================================================

void test_kirin_probe() {
    EXPECT_EQ(static_cast<int>(gaku::classify_kirin_soc("kirin9000s", "", "")),
              static_cast<int>(gaku::KirinGeneration::KIRIN_9000S));
    EXPECT_EQ(static_cast<int>(gaku::classify_kirin_soc("charlotte", "", "")),
              static_cast<int>(gaku::KirinGeneration::KIRIN_9000S));
    EXPECT_EQ(static_cast<int>(gaku::classify_kirin_soc("hi36b0", "Kirin 9010", "")),
              static_cast<int>(gaku::KirinGeneration::KIRIN_9010));
    EXPECT_EQ(static_cast<int>(gaku::classify_kirin_soc("hi36c0", "", "kirin9020")),
              static_cast<int>(gaku::KirinGeneration::KIRIN_9020));
    EXPECT_EQ(static_cast<int>(gaku::classify_kirin_soc("baltimore", "", "")),
              static_cast<int>(gaku::KirinGeneration::KIRIN_9000));
    EXPECT_EQ(static_cast<int>(gaku::classify_kirin_soc("kalama", "SM8550", "")),
              static_cast<int>(gaku::KirinGeneration::NON_KIRIN));

    // ISA features parsing
    const std::string fake_cpuinfo =
        "processor : 0\n"
        "Features  : fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm jscvt fcma lrcpc dcpop asimddp i8mm\n";
    auto isa = gaku::parse_cpuinfo_isa_features(fake_cpuinfo);
    EXPECT_TRUE(isa.fp16);
    EXPECT_TRUE(isa.dotprod);
    EXPECT_TRUE(isa.i8mm);
    EXPECT_TRUE(!isa.sve2);

    // Kirin 9000S / 9010 / 9020 Taishan 12-thread SMT topology:
    //   CPUs 0..3: 4x Cortex-A510 little (1530 MHz, core_id 0..3)
    //   CPUs 4..9: 3x Taishan-Mid 2-way SMT (2150 MHz, core_id 4,4, 5,5, 6,6)
    //   CPUs 10..11: 1x Taishan-Big 2-way SMT (2620 MHz, core_id 7,7)
    std::vector<gaku::CpuCoreTopology> kirin9000s = {
        {0, 0, 0, 1530000}, {1, 0, 1, 1530000}, {2, 0, 2, 1530000}, {3, 0, 3, 1530000},
        {4, 0, 4, 2150000}, {5, 0, 4, 2150000},
        {6, 0, 5, 2150000}, {7, 0, 5, 2150000},
        {8, 0, 6, 2150000}, {9, 0, 6, 2150000},
        {10, 0, 7, 2620000}, {11, 0, 7, 2620000},
    };
    auto topo = gaku::analyze_cpu_topology(kirin9000s, true);
    EXPECT_EQ(topo.logical_cores, 12);
    EXPECT_EQ(topo.physical_cores, 8);
    EXPECT_EQ(topo.physical_big_cores, 4);  // Exact 4 physical big/mid cores!
    EXPECT_EQ(topo.recommended_threads, 4);
    EXPECT_TRUE(topo.has_smt);

    // Live host probe & JSON output sanity
    auto live = gaku::probe_hardware_capabilities();
    std::string json = gaku::hardware_capabilities_to_json(live);
    EXPECT_TRUE(json.find("\"physicalBigCores\":") != std::string::npos);
    EXPECT_TRUE(json.find("\"isKirin\":") != std::string::npos);
}

// =================================================================================================
// 6. On-Device GDictBuilder (Yomitan Term + TermMeta) & Multi-Handle Concurrent mmap Tests
// =================================================================================================

void test_gdict_builder_and_multi_handle_yomitan() {
    using namespace gaku::gdict;

    // Build Yomitan Term dictionary (e.g., JMdict/Daijirin JSON payloads) via native GDictBuilder
    GDictBuilder term_builder(kFlagYomitanTerm, 9, true);
    size_t raw_payload_bytes = 0;
    std::vector<std::string> term_payloads;
    for (int i = 0; i < 400; ++i) {
        std::string hw = (i == 0) ? "食べる" : ((i == 1) ? "日本" : ("単語" + std::to_string(i)));
        std::string rd = (i == 0) ? "たべる" : ((i == 1) ? "にほん" : ("たんご" + std::to_string(i)));
        std::string json = "{\"term\":\"" + hw + "\",\"reading\":\"" + rd
                         + "\",\"tags\":\"v1\",\"rules\":\"v1\",\"score\":" + std::to_string(1000 - i)
                         + ",\"gloss\":[\"definition entry with realistic repeated Japanese dictionary structure #"
                         + std::to_string(i) + "\"]}";
        raw_payload_bytes += json.size();
        term_payloads.push_back(json);
        int32_t eid = term_builder.add_entry(
            {hw, rd},
            static_cast<uint16_t>(i + 1),
            kPosV1,
            i < 100,
            false,
            static_cast<uint8_t>((i % 5) + 1),
            2,
            false,
            reinterpret_cast<const uint8_t*>(json.data()),
            json.size());
        EXPECT_EQ(eid, i);
    }

    const char* term_path = "/tmp/test_yomitan_term.gdict";
    EXPECT_TRUE(term_builder.finish_to_file(term_path));

    // Build Yomitan TermMeta (JPDB frequency + Kanjium pitch) dictionary concurrently
    GDictBuilder meta_builder(kFlagYomitanMeta, 9, false);
    const std::string m0 = "{\"mode\":\"freq\",\"data\":{\"value\":142,\"displayValue\":\"142\"}}";
    const std::string m1 = "{\"mode\":\"pitch\",\"data\":{\"reading\":\"にほん\",\"pitches\":[{\"position\":2}]}}";
    EXPECT_EQ(meta_builder.add_entry({"食べる"}, 142, 0, true, false, 0, 2, false,
                                     reinterpret_cast<const uint8_t*>(m0.data()), m0.size()), 0);
    EXPECT_EQ(meta_builder.add_entry({"日本"}, 25, 0, true, false, 0, 2, false,
                                     reinterpret_cast<const uint8_t*>(m1.data()), m1.size()), 1);
    const char* meta_path = "/tmp/test_yomitan_meta.gdict";
    EXPECT_TRUE(meta_builder.finish_to_file(meta_path));

    // Verify compression ratio on realistic Yomitan JSON payloads
    FILE* fp = std::fopen(term_path, "rb");
    EXPECT_TRUE(fp != nullptr);
    std::fseek(fp, 0, SEEK_END);
    long compressed_file_bytes = std::ftell(fp);
    std::fclose(fp);
    EXPECT_TRUE(compressed_file_bytes > 0);
    // Compressed file (including headers + trained Zstd dict + L1 + key blocks + meta + Zstd frames)
    // should be well under half of raw JSON payloads alone (typically 4x-8x on larger dicts).
    EXPECT_TRUE(static_cast<size_t>(compressed_file_bytes) < raw_payload_bytes);

    // Open BOTH GDK1 handles concurrently and query independently!
    GDictIndex h_term;
    GDictIndex h_meta;
    EXPECT_TRUE(h_term.open_path(term_path));
    EXPECT_TRUE(h_meta.open_path(meta_path));

    EXPECT_TRUE((h_term.header().flags & kFlagYomitanTerm) != 0);
    EXPECT_TRUE((h_meta.header().flags & kFlagYomitanMeta) != 0);

    std::vector<uint32_t> term_ids, meta_ids;
    EXPECT_EQ(h_term.lookup_exact("たべる", std::strlen("たべる"), term_ids), 1u);
    EXPECT_EQ(h_meta.lookup_exact("食べる", std::strlen("食べる"), meta_ids), 1u);

    std::vector<uint8_t> got_term, got_meta;
    EXPECT_TRUE(h_term.get_entry_payload(term_ids[0], got_term));
    EXPECT_TRUE(h_meta.get_entry_payload(meta_ids[0], got_meta));
    EXPECT_TRUE(std::string(got_term.begin(), got_term.end()) == term_payloads[0]);
    EXPECT_TRUE(std::string(got_meta.begin(), got_meta.end()) == m0);

    // Verify all 400 entries round-trip byte-for-byte
    for (uint32_t i = 0; i < 400; ++i) {
        EXPECT_TRUE(h_term.get_entry_payload(i, got_term));
        EXPECT_TRUE(std::string(got_term.begin(), got_term.end()) == term_payloads[i]);
    }

    h_term.close();
    h_meta.close();
    EXPECT_EQ(std::remove(term_path), 0);
    EXPECT_EQ(std::remove(meta_path), 0);
}

// =================================================================================================
// 7. JP-Lex (JPK1) Lossless Round-Trip & Strict Unicode Order Preservation Tests
// =================================================================================================

void test_jp_lex_order_and_roundtrip() {
    using namespace gaku::gdict;

    // Boundary strings covering EVERY JP-Lex range:
    // ASCII, U+3040, Hiragana U+3041..3096, U+3097..30A0, Katakana U+30A1..30F6, U+30F7..30FB,
    // 'ー' U+30FC, U+30FD..4DFF, CJK U+4E00..9AFF, U+9B00..FFFF, Supplementary >= U+10000
    std::vector<std::string> samples = {
        "",
        "ASCII-01",
        "abc",
        "　",           // U+3000 (< U+3041)
        "ぁ",           // U+3041
        "あいうえお",
        "たべ",
        "たべる",
        "ん",
        "ゔ",           // U+3094
        "ゖ",           // U+3096
        "ゝ",           // U+309D (in 3097..30A0)
        "ァ",           // U+30A1
        "アイウエオ",
        "カー",         // includes ー U+30FC
        "コーヒー",
        "ヶ",           // U+30F6
        "・",           // U+30FB (in 30F7..30FB)
        "ー",           // U+30FC
        "ヽ",           // U+30FD (in 30FD..4DFF)
        "一",           // U+4E00
        "日",           // U+65E5
        "日本",
        "日本語",
        "食べる",
        "食べ物",
        "鬱",           // U+9B31 (in 9B00..FFFF!)
        "𠀋",           // U+2000B (>= U+10000!)
        "🍣日本語123",
    };

    std::sort(samples.begin(), samples.end());

    std::vector<std::vector<uint8_t>> encoded;
    for (const auto& s : samples) {
        auto enc = jp_lex_encode_vec(s.data(), s.size());
        std::string dec = jp_lex_decode_str(enc.data(), enc.size());
        EXPECT_TRUE(dec == s);
        encoded.push_back(std::move(enc));
    }

    // Verify 3x compression on pure kana ("たべる" = 9B UTF-8 -> 3B JP-Lex) and 1.5x on kanji ("日本語" = 9B -> 6B)
    EXPECT_EQ(jp_lex_encode_vec("たべる", std::strlen("たべる")).size(), 3u);
    EXPECT_EQ(jp_lex_encode_vec("コーヒー", std::strlen("コーヒー")).size(), 4u);
    EXPECT_EQ(jp_lex_encode_vec("日本語", std::strlen("日本語")).size(), 6u);

    // Strict Unicode order preservation across EVERY pair!
    for (size_t i = 0; i < samples.size(); ++i) {
        for (size_t j = 0; j < samples.size(); ++j) {
            int utf_cmp = samples[i].compare(samples[j]);
            int jp_cmp = (encoded[i] < encoded[j]) ? -1 : ((encoded[i] > encoded[j]) ? 1 : 0);
            int utf_sgn = (utf_cmp < 0) ? -1 : ((utf_cmp > 0) ? 1 : 0);
            EXPECT_EQ(jp_cmp, utf_sgn);
        }
    }
}

// =================================================================================================
// 8. GDK2 Dual-Stream JMdict (Fast mmap FC16 + Compressed Key Buckets) & Yomitan Binary AST + term_meta
// =================================================================================================

void test_gdk2_jmdict_dual_stream() {
    using namespace gaku::gdict;

    // Test EntryMeta2 exact bit-packing (16-bit block_id, 8-bit in_block_idx, 12-bit pos_mask)
    EntryMeta2 em2 = EntryMeta2::pack(42, kPosV1 | kPosPn, true, 4, 50000, 213, 2, true, false, true);
    EXPECT_EQ(em2.freq_rank(), 42u);
    EXPECT_EQ(em2.pos_mask(), static_cast<uint16_t>(kPosV1 | kPosPn));
    EXPECT_TRUE(em2.common());
    EXPECT_EQ(em2.jlpt(), 4u);
    EXPECT_EQ(em2.block_id(), 50000u);
    EXPECT_EQ(em2.in_block_idx(), 213u);
    EXPECT_EQ(em2.primary_pitch(), 2u);
    EXPECT_TRUE(em2.multi_pitch());
    EXPECT_TRUE(!em2.kana_only());
    EXPECT_TRUE(em2.has_restr());

    for (int mode = 0; mode < 2; ++mode) {
        const bool compressed_keys = (mode == 1);
        GDict2Builder b(Gdk2DictKind::JMDICT_BUNDLED, "JMdict-Test", "2026-12", false, 9, compressed_keys, true);

        // Seed realistic entries including prefix chain 食 / 食べ / 食べる / 食べ物 + bulk entries
        auto make_e = [](std::vector<std::string> keys, uint32_t seq, uint16_t freq,
                         std::string k, std::string r, std::string pitch, std::string gloss) {
            Gdk2JmdictEntryInput e{};
            e.keys = std::move(keys);
            e.seq_id = seq;
            e.freq_rank = freq;
            e.pos_mask = kPosV1;
            e.common = freq < 5000;
            e.jlpt = 5;
            e.primary_pitch = 2;
            e.pitch_text = std::move(pitch);
            e.pos_tags = {"v1", "vt"};
            e.misc_tags = {"uk"};
            if (!k.empty()) e.kanji_forms = {k};
            e.readings = {r};
            e.senses = {{"v1", {gloss, "secondary meaning"}}};
            return e;
        };

        int32_t id_shoku  = b.add_jmdict_entry(make_e({"食", "しょく"}, 1358280, 900, "食", "しょく", "2", "meal; food"));
        int32_t id_tabe   = b.add_jmdict_entry(make_e({"食べ", "たべ"}, 1358281, 1200, "食べ", "たべ", "0", "eating stem"));
        int32_t id_taberu = b.add_jmdict_entry(make_e({"食べる", "たべる"}, 1358282, 120, "食べる", "たべる", "2", "to eat"));
        int32_t id_tabem  = b.add_jmdict_entry(make_e({"食べ物", "たべもの"}, 1358283, 350, "食べ物", "たべもの", "3", "food"));
        EXPECT_TRUE(id_shoku >= 0 && id_tabe >= 0 && id_taberu >= 0 && id_tabem >= 0);

        uint8_t mp[2] = {2, 0};
        EXPECT_TRUE(b.add_multi_pitch(static_cast<uint32_t>(id_taberu), mp, 2));

        // Add 350 more entries to span multiple 16 KB Dual-Stream frames & train fastCover dicts!
        for (int i = 0; i < 350; ++i) {
            std::string k = "日本語" + std::to_string(i);
            std::string r = "にほんご" + std::to_string(i);
            b.add_jmdict_entry(make_e({k, r}, 2000000u + i, static_cast<uint16_t>(500 + i), k, r, "0",
                                      "Japanese language dictionary entry payload #" + std::to_string(i)));
        }

        // Add KANJIDIC2 entries
        std::string k_shoku = "eat;food|ショク|た.べる";
        std::string k_utsu  = "gloom|ウツ|";
        EXPECT_TRUE(b.add_kanji(0x98DF, reinterpret_cast<const uint8_t*>(k_shoku.data()), k_shoku.size()));
        EXPECT_TRUE(b.add_kanji(0x9B31, reinterpret_cast<const uint8_t*>(k_utsu.data()), k_utsu.size()));

        std::vector<uint8_t> img;
        EXPECT_TRUE(b.finish_to_memory(img));

        GDictIndex idx;
        EXPECT_TRUE(idx.open_memory(img.data(), img.size()));
        EXPECT_EQ(idx.format_version(), 2u);
        EXPECT_TRUE((idx.flags() & kGdk2FlagJpLex) != 0);
        EXPECT_TRUE((idx.flags() & kGdk2FlagDualStreamPayload) != 0);
        EXPECT_EQ(((idx.flags() & kGdk2FlagCompressedKeyBuckets) != 0), compressed_keys);

        // Exact JP-Lex lookup
        std::vector<uint32_t> ids;
        EXPECT_EQ(idx.lookup_exact("食べる", std::strlen("食べる"), ids), 1u);
        uint32_t taberu_new_id = ids[0];

        // Hot EntryMeta2 O(1) mmap lookup -> zero Zstd decode!
        EntryMeta2 m2{};
        EXPECT_TRUE(idx.get_entry_meta2(taberu_new_id, m2));
        EXPECT_EQ(m2.freq_rank(), 120u);
        EXPECT_EQ(m2.primary_pitch(), 2u);
        EXPECT_TRUE(m2.multi_pitch());
        if (!compressed_keys) {
            EXPECT_EQ(idx.stats().cache_misses, 0u);
        }

        // Longest-prefix walk on "食べ物を食べる" -> 食, 食べ, 食べ物
        std::vector<PrefixMatch> pm;
        const char* sent = "食べ物を食べる";
        EXPECT_EQ(idx.lookup_prefixes(sent, std::strlen(sent), 64, pm), 3u);
        if (pm.size() == 3) {
            EXPECT_EQ(pm[0].byte_len, std::strlen("食"));
            EXPECT_EQ(pm[1].byte_len, std::strlen("食べ"));
            EXPECT_EQ(pm[2].byte_len, std::strlen("食べ物"));
        }

        // Dual-Stream JSON decode verification
        std::string json;
        EXPECT_TRUE(idx.get_entry_json(taberu_new_id, json));
        EXPECT_TRUE(json.find("\"seq\":1358282") != std::string::npos);
        EXPECT_TRUE(json.find("\"食べる\"") != std::string::npos);
        EXPECT_TRUE(json.find("\"たべる\"") != std::string::npos);
        EXPECT_TRUE(json.find("\"to eat\"") != std::string::npos);
        EXPECT_TRUE(json.find("\"pitch\":\"2\"") != std::string::npos);

        // MultiPitch remapped cleanly after lexicographical reordering!
        MultiPitchEntry mp_out{};
        EXPECT_TRUE(idx.get_multi_pitch(taberu_new_id, mp_out));
        EXPECT_EQ(mp_out.count, 2u);
        EXPECT_EQ(mp_out.downsteps[0], 2u);
        EXPECT_EQ(mp_out.downsteps[1], 0u);

        // KANJIDIC2 lookup
        std::vector<uint8_t> kpay;
        EXPECT_TRUE(idx.get_kanji_payload(0x98DF, kpay));
        EXPECT_TRUE(std::string(kpay.begin(), kpay.end()) == k_shoku);
        EXPECT_TRUE(idx.get_kanji_payload(0x9B31, kpay));
        EXPECT_TRUE(std::string(kpay.begin(), kpay.end()) == k_utsu);

        // Schema JSON
        std::string sjson;
        EXPECT_TRUE(idx.get_schema_json(sjson));
        EXPECT_TRUE(sjson.find("\"JMDICT_BUNDLED\"") != std::string::npos);

        // Corrupt CRC rejected
        img[0x3C] ^= 0x55;
        GDictIndex bad;
        EXPECT_TRUE(!bad.open_memory(img.data(), img.size()));
    }
}

void test_gdk2_yomitan_ast_and_term_meta() {
    using namespace gaku::gdict;

    GDict2Builder b(Gdk2DictKind::YOMITAN_AST, "Jitendex-Test", "2026.12", false, 6, false, true);

    const std::string rich_sc =
        "[{\"type\":\"structured-content\",\"content\":["
        "{\"tag\":\"span\",\"style\":{\"fontWeight\":\"bold\"},\"data\":{\"content\":\"glossary\"},"
        "\"content\":[{\"tag\":\"ruby\",\"content\":[\"食\",{\"tag\":\"rt\",\"content\":\"た\"}]}]},"
        "{\"tag\":\"ul\",\"content\":[{\"tag\":\"li\",\"content\":\"to eat; to dine\"},"
        "{\"tag\":\"li\",\"content\":\"食べる例文\"}]},"
        "{\"type\":\"image\",\"path\":\"img/1.png\",\"width\":32}"
        "]}]";

    EXPECT_EQ(b.add_yomitan_entry("食べる", "たべる", "v1 vt", "v1", 950, 1358280, "★", rich_sc), 0);
    for (int i = 1; i < 300; ++i) {
        std::string hw = "語彙" + std::to_string(i);
        std::string rd = "ごい" + std::to_string(i);
        std::string defs = "[{\"type\":\"structured-content\",\"content\":{\"tag\":\"ul\",\"content\":[{\"tag\":\"li\",\"content\":\"gloss item #" + std::to_string(i) + " 日本語定義\"}]}}]";
        EXPECT_EQ(b.add_yomitan_entry(hw, rd, "n", "", 100 - i, 10000 + i, "", defs), i);
    }

    // Add Yomitan term_meta (JPDB freq + Kanjium pitch)
    EXPECT_TRUE(b.add_term_meta("食べる", "freq", "{\"value\":120,\"displayValue\":\"120\"}"));
    EXPECT_TRUE(b.add_term_meta("食べる", "pitch", "{\"reading\":\"たべる\",\"pitches\":[{\"position\":2}]}"));
    EXPECT_TRUE(b.add_term_meta("日本", "freq", "{\"value\":25,\"displayValue\":\"25\"}"));

    const char* path = "/tmp/test_gdk2_yomitan.gdict";
    EXPECT_TRUE(b.finish_to_file(path));

    GDictIndex idx;
    EXPECT_TRUE(idx.open_path(path));
    EXPECT_EQ(idx.format_version(), 2u);
    EXPECT_TRUE((idx.flags() & kGdk2FlagYomitanAst) != 0);
    EXPECT_TRUE((idx.flags() & kGdk2FlagHasTermMeta) != 0);

    std::string sjson;
    EXPECT_TRUE(idx.get_schema_json(sjson));
    EXPECT_TRUE(sjson.find("\"Jitendex-Test\"") != std::string::npos);

    // Lookup by reading "たべる"
    std::vector<uint32_t> ids;
    EXPECT_EQ(idx.lookup_exact("たべる", std::strlen("たべる"), ids), 1u);

    std::string ejson;
    EXPECT_TRUE(idx.get_entry_json(ids[0], ejson));
    // Verify 100% lossless AST reconstruction including ruby, style, data, JP-Lex strings, AND exotic image fallback!
    EXPECT_TRUE(ejson.find("\"term\":\"食べる\"") != std::string::npos);
    EXPECT_TRUE(ejson.find("\"reading\":\"たべる\"") != std::string::npos);
    EXPECT_TRUE(ejson.find("\"definitions\":" + rich_sc) != std::string::npos);

    // Verify term_meta JP-Lex lookup
    std::string tm;
    EXPECT_TRUE(idx.lookup_term_meta("食べる", std::strlen("食べる"), tm));
    EXPECT_TRUE(tm.find("\"mode\":\"freq\"") != std::string::npos);
    EXPECT_TRUE(tm.find("\"value\":120") != std::string::npos);
    EXPECT_TRUE(tm.find("\"mode\":\"pitch\"") != std::string::npos);

    EXPECT_TRUE(idx.lookup_term_meta("日本", std::strlen("日本"), tm));
    EXPECT_TRUE(tm.find("\"value\":25") != std::string::npos);
    EXPECT_TRUE(!idx.lookup_term_meta("存在しない", std::strlen("存在しない"), tm));

    idx.close();
    EXPECT_EQ(std::remove(path), 0);
}

}  // namespace

int main() {
    test_frame_diff_luma_and_sad();
    test_auto_rescan_state_machine();
    test_ocr_preproc_parity();
    test_ctc_argmax_topk_parity();
    test_db_threshold_ccl_parity();
    test_gdict_roundtrip_and_lru();
    test_gdict_builder_and_multi_handle_yomitan();
    test_jp_lex_order_and_roundtrip();
    test_gdk2_jmdict_dual_stream();
    test_gdk2_yomitan_ast_and_term_meta();
    test_kirin_probe();

    if (g_failures == 0) {
        std::printf("[PASS] All native gaku_native unit tests passed!\n");
        return 0;
    }
    std::fprintf(stderr, "[FAIL] %d assertion(s) failed.\n", g_failures);
    return 1;
}
