#include "gaku_native/frame_diff.h"
#include "gaku_native/mca_markers.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) && defined(__SSE2__)
#include <emmintrin.h>
#endif

namespace gaku {

namespace {

GAKU_ALWAYS_INLINE int32_t clamp_i32(int32_t v, int32_t lo, int32_t hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

// Computes 64 BT.601 luma bytes from 64 gathered RGBA8888 pixels (256 bytes, 16-byte aligned).
// Optionally fuses deadband-6 abs-diff and accumulates into 8 tile SAD slots for this row.
static void rgba64_to_luma_and_sad_row(
    const uint8_t* GAKU_RESTRICT rgba64,
    uint8_t* GAKU_RESTRICT out_luma64,
    const uint8_t* GAKU_RESTRICT ref_luma64,
    uint16_t* GAKU_RESTRICT row_tile_sad8,
    uint8_t deadband) {
#if defined(__aarch64__)
    const uint8x8_t c_r = vdup_n_u8(77);
    const uint8x8_t c_g = vdup_n_u8(150);
    const uint8x8_t c_b = vdup_n_u8(29);
    const uint8x16_t v_dead = vdupq_n_u8(deadband);

    for (int32_t i = 0; i < 64; i += 16) {
        GAKU_MCA_BEGIN("frame_diff_rgba_luma_sad_neon");
        uint8x16x4_t px = vld4q_u8(rgba64 + i * 4);
        // Low 8 pixels
        uint16x8_t lo = vmull_u8(vget_low_u8(px.val[0]), c_r);
        lo = vmlal_u8(lo, vget_low_u8(px.val[1]), c_g);
        lo = vmlal_u8(lo, vget_low_u8(px.val[2]), c_b);
        // High 8 pixels
        uint16x8_t hi = vmull_u8(vget_high_u8(px.val[0]), c_r);
        hi = vmlal_u8(hi, vget_high_u8(px.val[1]), c_g);
        hi = vmlal_u8(hi, vget_high_u8(px.val[2]), c_b);

        uint8x16_t y16 = vcombine_u8(vshrn_n_u16(lo, 8), vshrn_n_u16(hi, 8));
        vst1q_u8(out_luma64 + i, y16);

        if (ref_luma64 != nullptr && row_tile_sad8 != nullptr) {
            uint8x16_t ref16 = vld1q_u8(ref_luma64 + i);
            uint8x16_t diff = vqsubq_u8(vabdq_u8(y16, ref16), v_dead);
            uint32_t s0 = vaddlv_u8(vget_low_u8(diff));
            uint32_t s1 = vaddlv_u8(vget_high_u8(diff));
            int32_t tx = i >> 3;
            row_tile_sad8[tx]     = static_cast<uint16_t>(row_tile_sad8[tx] + s0);
            row_tile_sad8[tx + 1] = static_cast<uint16_t>(row_tile_sad8[tx + 1] + s1);
        }
        GAKU_MCA_END("frame_diff_rgba_luma_sad_neon");
    }
#elif defined(__x86_64__) && defined(__SSE2__)
    const __m128i v_dead = _mm_set1_epi8(static_cast<char>(deadband));
    const __m128i v_zero = _mm_setzero_si128();
    const __m128i c_r = _mm_set1_epi16(77);
    const __m128i c_g = _mm_set1_epi16(150);
    const __m128i c_b = _mm_set1_epi16(29);
    const __m128i m_byte = _mm_set1_epi32(0x000000FF);

    for (int32_t i = 0; i < 64; i += 16) {
        GAKU_MCA_BEGIN("frame_diff_rgba_luma_sad_sse2");
        // Load 16 RGBA pixels as 4x 128-bit chunks (4 pixels each)
        __m128i p0 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(rgba64 + (i + 0) * 4));
        __m128i p1 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(rgba64 + (i + 4) * 4));
        __m128i p2 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(rgba64 + (i + 8) * 4));
        __m128i p3 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(rgba64 + (i + 12) * 4));

        // Extract R, G, B into 16-bit lanes for 8 pixels (lo) and 8 pixels (hi)
        __m128i r_lo = _mm_packs_epi32(_mm_and_si128(p0, m_byte), _mm_and_si128(p1, m_byte));
        __m128i g_lo = _mm_packs_epi32(_mm_and_si128(_mm_srli_epi32(p0, 8), m_byte),
                                       _mm_and_si128(_mm_srli_epi32(p1, 8), m_byte));
        __m128i b_lo = _mm_packs_epi32(_mm_and_si128(_mm_srli_epi32(p0, 16), m_byte),
                                       _mm_and_si128(_mm_srli_epi32(p1, 16), m_byte));

        __m128i r_hi = _mm_packs_epi32(_mm_and_si128(p2, m_byte), _mm_and_si128(p3, m_byte));
        __m128i g_hi = _mm_packs_epi32(_mm_and_si128(_mm_srli_epi32(p2, 8), m_byte),
                                       _mm_and_si128(_mm_srli_epi32(p3, 8), m_byte));
        __m128i b_hi = _mm_packs_epi32(_mm_and_si128(_mm_srli_epi32(p2, 16), m_byte),
                                       _mm_and_si128(_mm_srli_epi32(p3, 16), m_byte));

        __m128i y_lo = _mm_srli_epi16(
            _mm_add_epi16(_mm_add_epi16(_mm_mullo_epi16(r_lo, c_r), _mm_mullo_epi16(g_lo, c_g)),
                          _mm_mullo_epi16(b_lo, c_b)), 8);
        __m128i y_hi = _mm_srli_epi16(
            _mm_add_epi16(_mm_add_epi16(_mm_mullo_epi16(r_hi, c_r), _mm_mullo_epi16(g_hi, c_g)),
                          _mm_mullo_epi16(b_hi, c_b)), 8);

        __m128i y16 = _mm_packus_epi16(y_lo, y_hi);
        _mm_storeu_si128(reinterpret_cast<__m128i*>(out_luma64 + i), y16);

        if (ref_luma64 != nullptr && row_tile_sad8 != nullptr) {
            __m128i ref16 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(ref_luma64 + i));
            __m128i diff = _mm_or_si128(_mm_subs_epu8(y16, ref16), _mm_subs_epu8(ref16, y16));
            __m128i db = _mm_subs_epu8(diff, v_dead);
            __m128i sad2 = _mm_sad_epu8(db, v_zero);
            int32_t tx = i >> 3;
            uint32_t s0 = static_cast<uint32_t>(_mm_cvtsi128_si32(sad2));
            uint32_t s1 = static_cast<uint32_t>(_mm_cvtsi128_si32(_mm_srli_si128(sad2, 8)));
            row_tile_sad8[tx]     = static_cast<uint16_t>(row_tile_sad8[tx] + s0);
            row_tile_sad8[tx + 1] = static_cast<uint16_t>(row_tile_sad8[tx + 1] + s1);
        }
        GAKU_MCA_END("frame_diff_rgba_luma_sad_sse2");
    }
#else
    for (int32_t i = 0; i < 64; ++i) {
        const uint8_t* p = rgba64 + i * 4;
        uint8_t y = static_cast<uint8_t>((77u * p[0] + 150u * p[1] + 29u * p[2]) >> 8);
        out_luma64[i] = y;
        if (ref_luma64 != nullptr && row_tile_sad8 != nullptr) {
            int32_t d = static_cast<int32_t>(y) - static_cast<int32_t>(ref_luma64[i]);
            int32_t ad = d < 0 ? -d : d;
            int32_t db = ad > deadband ? (ad - deadband) : 0;
            row_tile_sad8[i >> 3] = static_cast<uint16_t>(row_tile_sad8[i >> 3] + db);
        }
    }
#endif
}

}  // namespace

uint32_t luma_tile_sad(
    const uint8_t* GAKU_RESTRICT curr_luma,
    const uint8_t* GAKU_RESTRICT ref_luma,
    uint16_t* GAKU_RESTRICT out_tile_sad,
    uint8_t deadband) {
    if (!curr_luma || !ref_luma || !out_tile_sad) return 0;

    uint32_t total = 0;

#if defined(__aarch64__)
    const uint8x16_t v_dead = vdupq_n_u8(deadband);
    for (int32_t ty = 0; ty < kTileRows; ++ty) {
        // 8 tiles across this tile-row, processed 2 tiles (16 bytes) at a time.
        uint16x8_t acc01 = vdupq_n_u16(0);
        uint16x8_t acc23 = vdupq_n_u16(0);
        uint16x8_t acc45 = vdupq_n_u16(0);
        uint16x8_t acc67 = vdupq_n_u16(0);

        const int32_t y_base = ty * 8;
        GAKU_MCA_BEGIN("luma_tile_sad_neon");
        for (int32_t dy = 0; dy < 8; ++dy) {
            const int32_t row_off = (y_base + dy) * kLumaW;
            const uint8_t* c = curr_luma + row_off;
            const uint8_t* r = ref_luma + row_off;

            uint8x16_t d01 = vqsubq_u8(vabdq_u8(vld1q_u8(c + 0),  vld1q_u8(r + 0)),  v_dead);
            uint8x16_t d23 = vqsubq_u8(vabdq_u8(vld1q_u8(c + 16), vld1q_u8(r + 16)), v_dead);
            uint8x16_t d45 = vqsubq_u8(vabdq_u8(vld1q_u8(c + 32), vld1q_u8(r + 32)), v_dead);
            uint8x16_t d67 = vqsubq_u8(vabdq_u8(vld1q_u8(c + 48), vld1q_u8(r + 48)), v_dead);

            acc01 = vpadalq_u8(acc01, d01);
            acc23 = vpadalq_u8(acc23, d23);
            acc45 = vpadalq_u8(acc45, d45);
            acc67 = vpadalq_u8(acc67, d67);
        }
        GAKU_MCA_END("luma_tile_sad_neon");

        uint16_t* dst = out_tile_sad + ty * kTileCols;
        dst[0] = static_cast<uint16_t>(vaddlv_u16(vget_low_u16(acc01)));
        dst[1] = static_cast<uint16_t>(vaddlv_u16(vget_high_u16(acc01)));
        dst[2] = static_cast<uint16_t>(vaddlv_u16(vget_low_u16(acc23)));
        dst[3] = static_cast<uint16_t>(vaddlv_u16(vget_high_u16(acc23)));
        dst[4] = static_cast<uint16_t>(vaddlv_u16(vget_low_u16(acc45)));
        dst[5] = static_cast<uint16_t>(vaddlv_u16(vget_high_u16(acc45)));
        dst[6] = static_cast<uint16_t>(vaddlv_u16(vget_low_u16(acc67)));
        dst[7] = static_cast<uint16_t>(vaddlv_u16(vget_high_u16(acc67)));

        for (int32_t tx = 0; tx < kTileCols; ++tx) total += dst[tx];
    }
#elif defined(__x86_64__) && defined(__SSE2__)
    const __m128i v_dead = _mm_set1_epi8(static_cast<char>(deadband));
    const __m128i v_zero = _mm_setzero_si128();
    for (int32_t ty = 0; ty < kTileRows; ++ty) {
        __m128i acc01 = _mm_setzero_si128();
        __m128i acc23 = _mm_setzero_si128();
        __m128i acc45 = _mm_setzero_si128();
        __m128i acc67 = _mm_setzero_si128();

        const int32_t y_base = ty * 8;
        GAKU_MCA_BEGIN("luma_tile_sad_sse2");
        for (int32_t dy = 0; dy < 8; ++dy) {
            const int32_t row_off = (y_base + dy) * kLumaW;
            const uint8_t* c = curr_luma + row_off;
            const uint8_t* r = ref_luma + row_off;

            auto row_pair_sad = [&](int32_t off) -> __m128i {
                __m128i vc = _mm_loadu_si128(reinterpret_cast<const __m128i*>(c + off));
                __m128i vr = _mm_loadu_si128(reinterpret_cast<const __m128i*>(r + off));
                __m128i diff = _mm_or_si128(_mm_subs_epu8(vc, vr), _mm_subs_epu8(vr, vc));
                return _mm_sad_epu8(_mm_subs_epu8(diff, v_dead), v_zero);
            };
            acc01 = _mm_add_epi64(acc01, row_pair_sad(0));
            acc23 = _mm_add_epi64(acc23, row_pair_sad(16));
            acc45 = _mm_add_epi64(acc45, row_pair_sad(32));
            acc67 = _mm_add_epi64(acc67, row_pair_sad(48));
        }
        GAKU_MCA_END("luma_tile_sad_sse2");

        uint16_t* dst = out_tile_sad + ty * kTileCols;
        dst[0] = static_cast<uint16_t>(_mm_cvtsi128_si32(acc01));
        dst[1] = static_cast<uint16_t>(_mm_cvtsi128_si32(_mm_srli_si128(acc01, 8)));
        dst[2] = static_cast<uint16_t>(_mm_cvtsi128_si32(acc23));
        dst[3] = static_cast<uint16_t>(_mm_cvtsi128_si32(_mm_srli_si128(acc23, 8)));
        dst[4] = static_cast<uint16_t>(_mm_cvtsi128_si32(acc45));
        dst[5] = static_cast<uint16_t>(_mm_cvtsi128_si32(_mm_srli_si128(acc45, 8)));
        dst[6] = static_cast<uint16_t>(_mm_cvtsi128_si32(acc67));
        dst[7] = static_cast<uint16_t>(_mm_cvtsi128_si32(_mm_srli_si128(acc67, 8)));

        for (int32_t tx = 0; tx < kTileCols; ++tx) total += dst[tx];
    }
#else
    std::memset(out_tile_sad, 0, sizeof(uint16_t) * kNumTiles);
    for (int32_t y = 0; y < kLumaH; ++y) {
        const int32_t ty = y >> 3;
        const uint8_t* c = curr_luma + y * kLumaW;
        const uint8_t* r = ref_luma + y * kLumaW;
        uint16_t* dst = out_tile_sad + ty * kTileCols;
        for (int32_t x = 0; x < kLumaW; ++x) {
            int32_t d = static_cast<int32_t>(c[x]) - static_cast<int32_t>(r[x]);
            int32_t ad = d < 0 ? -d : d;
            uint16_t db = ad > deadband ? static_cast<uint16_t>(ad - deadband) : 0;
            dst[x >> 3] = static_cast<uint16_t>(dst[x >> 3] + db);
            total += db;
        }
    }
#endif
    return total;
}

uint32_t roi_rgba_to_luma_tile_sad(
    const uint8_t* GAKU_RESTRICT rgba,
    int32_t row_stride,
    int32_t pixel_stride,
    int32_t img_w,
    int32_t img_h,
    int32_t roi_x,
    int32_t roi_y,
    int32_t roi_w,
    int32_t roi_h,
    uint8_t* GAKU_RESTRICT out_luma,
    const uint8_t* GAKU_RESTRICT ref_luma,
    uint16_t* GAKU_RESTRICT out_tile_sad,
    uint8_t deadband) {
    if (!rgba || !out_luma || img_w <= 0 || img_h <= 0 || roi_w <= 0 || roi_h <= 0 ||
        row_stride <= 0 || pixel_stride < 3) {
        return 0;
    }

    const int32_t x0 = clamp_i32(roi_x, 0, img_w - 1);
    const int32_t y0 = clamp_i32(roi_y, 0, img_h - 1);
    const int32_t x1 = clamp_i32(roi_x + roi_w, x0 + 1, img_w);
    const int32_t y1 = clamp_i32(roi_y + roi_h, y0 + 1, img_h);
    const int32_t eff_w = x1 - x0;
    const int32_t eff_h = y1 - y0;

    // Precompute 64 center-sampled horizontal byte offsets on stack (256 B in L1).
    int32_t x_byte_off[kLumaW];
    for (int32_t dx = 0; dx < kLumaW; ++dx) {
        int32_t sx = x0 + static_cast<int32_t>((static_cast<int64_t>(dx * 2 + 1) * eff_w) / (kLumaW * 2));
        sx = clamp_i32(sx, x0, x1 - 1);
        x_byte_off[dx] = sx * pixel_stride;
    }

    const bool do_sad = (ref_luma != nullptr && out_tile_sad != nullptr);
    if (do_sad) {
        std::memset(out_tile_sad, 0, sizeof(uint16_t) * kNumTiles);
    }

    alignas(16) uint32_t row_px[kLumaW];

    for (int32_t dy = 0; dy < kLumaH; ++dy) {
        int32_t sy = y0 + static_cast<int32_t>((static_cast<int64_t>(dy * 2 + 1) * eff_h) / (kLumaH * 2));
        sy = clamp_i32(sy, y0, y1 - 1);
        const uint8_t* src_row = rgba + static_cast<int64_t>(sy) * row_stride;

        if (GAKU_LIKELY(pixel_stride == 4)) {
            for (int32_t dx = 0; dx < kLumaW; dx += 4) {
                uint32_t p0, p1, p2, p3;
                std::memcpy(&p0, src_row + x_byte_off[dx + 0], 4);
                std::memcpy(&p1, src_row + x_byte_off[dx + 1], 4);
                std::memcpy(&p2, src_row + x_byte_off[dx + 2], 4);
                std::memcpy(&p3, src_row + x_byte_off[dx + 3], 4);
                row_px[dx + 0] = p0;
                row_px[dx + 1] = p1;
                row_px[dx + 2] = p2;
                row_px[dx + 3] = p3;
            }
        } else {
            uint8_t* dst_b = reinterpret_cast<uint8_t*>(row_px);
            for (int32_t dx = 0; dx < kLumaW; ++dx) {
                const uint8_t* p = src_row + x_byte_off[dx];
                dst_b[dx * 4 + 0] = p[0];
                dst_b[dx * 4 + 1] = p[1];
                dst_b[dx * 4 + 2] = p[2];
                dst_b[dx * 4 + 3] = 255;
            }
        }

        uint8_t* out_row = out_luma + dy * kLumaW;
        const uint8_t* ref_row = do_sad ? (ref_luma + dy * kLumaW) : nullptr;
        uint16_t* tile_row = do_sad ? (out_tile_sad + (dy >> 3) * kTileCols) : nullptr;

        rgba64_to_luma_and_sad_row(
            reinterpret_cast<const uint8_t*>(row_px),
            out_row,
            ref_row,
            tile_row,
            deadband);
    }

    if (!do_sad) return 0;
    uint32_t total = 0;
    for (int32_t t = 0; t < kNumTiles; ++t) total += out_tile_sad[t];
    return total;
}

TileSadSummary summarize_tile_sads(
    const uint16_t tile_sad[kNumTiles],
    uint32_t osc_mask,
    uint16_t static_tile_sad_thresh) {
    TileSadSummary s{};
    for (int32_t t = 0; t < kNumTiles; ++t) {
        const uint16_t v = tile_sad[t];
        s.total_sad += v;
        if (v > s.max_all_tile_sad) s.max_all_tile_sad = v;
        const bool changed = (v > static_tile_sad_thresh);
        if (changed) {
            s.all_changed_tiles++;
            s.changed_mask |= (1u << t);
        }
        const bool is_osc = ((osc_mask >> t) & 1u) != 0;
        if (!is_osc) {
            s.non_osc_total_sad += v;
            if (v > s.max_non_osc_tile_sad) s.max_non_osc_tile_sad = v;
            if (changed) s.non_osc_changed_tiles++;
        }
    }
    return s;
}

// =================================================================================================
// AutoRescanStateMachine
// =================================================================================================

AutoRescanStateMachine::AutoRescanStateMachine(const RescanConfig& cfg) {
    configure(cfg);
}

void AutoRescanStateMachine::configure(const RescanConfig& cfg) {
    cfg_ = cfg;
    if (cfg_.static_ms < 50) cfg_.static_ms = 50;
    if (cfg_.static_ms > 500) cfg_.static_ms = 500;
}

void AutoRescanStateMachine::set_paused(bool paused) {
    if (paused) {
        state_ = RescanState::PAUSED;
    } else if (state_ == RescanState::PAUSED) {
        state_ = RescanState::IDLE;
        stable_since_ns_ = 0;
    }
}

void AutoRescanStateMachine::reset() {
    has_baseline_ = false;
    has_prev_ = false;
    has_prev2_ = false;
    stable_since_ns_ = 0;
    cooldown_until_ns_ = 0;
    osc_mask_ = 0;
    std::memset(osc_ttl_, 0, sizeof(osc_ttl_));
    std::memset(osc_hits_, 0, sizeof(osc_hits_));
    if (state_ != RescanState::PAUSED) {
        state_ = RescanState::IDLE;
    }
}

void AutoRescanStateMachine::update_baseline(const uint8_t luma[kLumaPixels], int64_t /*timestamp_ns*/) {
    if (!luma) return;
    std::memcpy(baseline_luma_, luma, kLumaPixels);
    std::memcpy(prev_luma_, luma, kLumaPixels);
    has_baseline_ = true;
    has_prev_ = true;
    has_prev2_ = false;
}

void AutoRescanStateMachine::update_baseline_from_rgba(
    const uint8_t* rgba, int32_t row_stride, int32_t pixel_stride,
    int32_t img_w, int32_t img_h,
    int32_t roi_x, int32_t roi_y, int32_t roi_w, int32_t roi_h,
    int64_t timestamp_ns) {
    roi_rgba_to_luma_tile_sad(
        rgba, row_stride, pixel_stride, img_w, img_h,
        roi_x, roi_y, roi_w, roi_h,
        scratch_luma_, nullptr, nullptr, cfg_.deadband);
    update_baseline(scratch_luma_, timestamp_ns);
}

void AutoRescanStateMachine::notify_ocr_complete(int64_t timestamp_ns) {
    if (state_ == RescanState::PAUSED) return;
    state_ = RescanState::COOLDOWN;
    cooldown_until_ns_ = timestamp_ns + static_cast<int64_t>(cfg_.cooldown_ms) * 1000000LL;
}

bool AutoRescanStateMachine::is_changed_from_summary(const TileSadSummary& s) const {
    const float max_tile_mean = static_cast<float>(s.max_non_osc_tile_sad) / static_cast<float>(kTilePixels);
    const float global_mean = static_cast<float>(s.non_osc_total_sad) / static_cast<float>(kLumaPixels);
    return (s.non_osc_changed_tiles >= cfg_.min_changed_tiles) ||
           (max_tile_mean > cfg_.tile_change_thresh) ||
           (global_mean > cfg_.global_change_thresh);
}

void AutoRescanStateMachine::update_oscillation_detector(
    const uint8_t curr[kLumaPixels],
    const uint16_t vs_prev_tile_sad[kNumTiles],
    uint16_t static_raw_thresh) {
    // Decay existing oscillation masks so stale cursor positions eventually expire.
    for (int32_t t = 0; t < kNumTiles; ++t) {
        if (osc_ttl_[t] > 0) {
            osc_ttl_[t]--;
            if (osc_ttl_[t] == 0) {
                osc_mask_ &= ~(1u << t);
                osc_hits_[t] = 0;
            }
        }
    }

    if (!has_prev_ || !has_prev2_) return;

    // Count tiles that changed vs prev.
    uint32_t changed_mask = 0;
    uint32_t changed_count = 0;
    for (int32_t t = 0; t < kNumTiles; ++t) {
        if (vs_prev_tile_sad[t] > static_raw_thresh) {
            changed_mask |= (1u << t);
            changed_count++;
        }
    }

    // Blinking VN cursor signature: 1..2 localized tiles flipped vs prev,
    // AND curr matches prev2 (A -> B -> A oscillation). Require 2 confirmations
    // before activating osc_mask_ so a one-shot transient flash is not misclassified.
    if (changed_count >= 1 && changed_count <= 2) {
        uint16_t vs_prev2_sad[kNumTiles];
        luma_tile_sad(curr, prev2_luma_, vs_prev2_sad, cfg_.deadband);
        bool all_reverted_to_prev2 = true;
        for (int32_t t = 0; t < kNumTiles; ++t) {
            if ((changed_mask & (1u << t)) && vs_prev2_sad[t] > static_raw_thresh) {
                all_reverted_to_prev2 = false;
                break;
            }
        }
        if (all_reverted_to_prev2) {
            for (int32_t t = 0; t < kNumTiles; ++t) {
                if (changed_mask & (1u << t)) {
                    if (osc_hits_[t] < 255) osc_hits_[t]++;
                    osc_ttl_[t] = static_cast<uint16_t>(cfg_.osc_ttl_frames);
                    if (osc_hits_[t] >= 2) {
                        osc_mask_ |= (1u << t);
                    }
                }
            }
        }
    }
}

void AutoRescanStateMachine::push_history(const uint8_t curr[kLumaPixels]) {
    if (has_prev_) {
        std::memcpy(prev2_luma_, prev_luma_, kLumaPixels);
        has_prev2_ = true;
    }
    std::memcpy(prev_luma_, curr, kLumaPixels);
    has_prev_ = true;
}

RescanDecision AutoRescanStateMachine::process_luma(const uint8_t luma[kLumaPixels], int64_t timestamp_ns) {
    RescanDecision dec{};
    dec.state = state_;
    dec.osc_mask = osc_mask_;

    if (!luma || state_ == RescanState::PAUSED) {
        dec.recommended_poll_ms = 0;
        return dec;
    }

    if (!has_baseline_) {
        update_baseline(luma, timestamp_ns);
        dec.state = RescanState::IDLE;
        dec.recommended_poll_ms = 40;
        return dec;
    }

    const uint16_t static_raw_thresh =
        static_cast<uint16_t>(std::lround(cfg_.tile_static_thresh * static_cast<float>(kTilePixels)));

    // Always evaluate curr vs prev to detect localized A->B->A blinking VN cursors.
    uint16_t vs_prev_sad[kNumTiles]{};
    if (has_prev_) {
        luma_tile_sad(luma, prev_luma_, vs_prev_sad, cfg_.deadband);
        update_oscillation_detector(luma, vs_prev_sad, static_raw_thresh);
    }

    dec.osc_mask = osc_mask_;

    switch (state_) {
        case RescanState::PAUSED:
            dec.recommended_poll_ms = 0;
            return dec;

        case RescanState::COOLDOWN: {
            push_history(luma);
            if (timestamp_ns >= cooldown_until_ns_) {
                state_ = RescanState::IDLE;
            }
            dec.state = state_;
            dec.recommended_poll_ms = 40;
            return dec;
        }

        case RescanState::TRIGGER_OCR: {
            // Stay in TRIGGER_OCR until caller invokes notify_ocr_complete() or update_baseline().
            push_history(luma);
            dec.state = state_;
            dec.should_trigger_ocr = false;
            dec.recommended_poll_ms = 40;
            return dec;
        }

        case RescanState::IDLE: {
            uint16_t vs_base_sad[kNumTiles];
            luma_tile_sad(luma, baseline_luma_, vs_base_sad, cfg_.deadband);
            TileSadSummary sum = summarize_tile_sads(vs_base_sad, osc_mask_, static_raw_thresh);

            dec.non_osc_changed_tiles = sum.non_osc_changed_tiles;
            dec.max_non_osc_tile_mean = static_cast<float>(sum.max_non_osc_tile_sad) / kTilePixels;
            dec.global_mean_sad = static_cast<float>(sum.non_osc_total_sad) / kLumaPixels;

            if (is_changed_from_summary(sum)) {
                state_ = RescanState::CHANGING;
                dec.state = state_;
                dec.recommended_poll_ms = 16;  // Ramp to 60 Hz
            } else {
                dec.state = RescanState::IDLE;
                dec.recommended_poll_ms = 40;  // 25 Hz power-saving poll
            }
            push_history(luma);
            return dec;
        }

        case RescanState::CHANGING: {
            TileSadSummary sum = summarize_tile_sads(vs_prev_sad, osc_mask_, static_raw_thresh);
            dec.non_osc_changed_tiles = sum.non_osc_changed_tiles;
            dec.max_non_osc_tile_mean = static_cast<float>(sum.max_non_osc_tile_sad) / kTilePixels;
            dec.global_mean_sad = static_cast<float>(sum.non_osc_total_sad) / kLumaPixels;

            if (sum.non_osc_changed_tiles == 0 && sum.max_non_osc_tile_sad <= static_raw_thresh) {
                std::memcpy(stable_anchor_, luma, kLumaPixels);
                stable_since_ns_ = timestamp_ns;
                state_ = RescanState::STABILIZING;
            }
            dec.state = state_;
            dec.recommended_poll_ms = 16;
            push_history(luma);
            return dec;
        }

        case RescanState::STABILIZING: {
            uint16_t vs_anchor_sad[kNumTiles];
            luma_tile_sad(luma, stable_anchor_, vs_anchor_sad, cfg_.deadband);
            TileSadSummary sum = summarize_tile_sads(vs_anchor_sad, osc_mask_, static_raw_thresh);

            dec.non_osc_changed_tiles = sum.non_osc_changed_tiles;
            dec.max_non_osc_tile_mean = static_cast<float>(sum.max_non_osc_tile_sad) / kTilePixels;
            dec.global_mean_sad = static_cast<float>(sum.non_osc_total_sad) / kLumaPixels;

            if (sum.non_osc_changed_tiles > 0 || sum.max_non_osc_tile_sad > static_raw_thresh) {
                // Visual scene moved again before static_ms elapsed -> back to CHANGING.
                state_ = RescanState::CHANGING;
                dec.state = state_;
                dec.recommended_poll_ms = 16;
                push_history(luma);
                return dec;
            }

            const int64_t elapsed_ns = timestamp_ns - stable_since_ns_;
            const int64_t target_ns = static_cast<int64_t>(cfg_.static_ms) * 1000000LL;
            dec.stable_elapsed_ms = elapsed_ns / 1000000LL;

            if (elapsed_ns >= target_ns) {
                // Baseline revert check: did scene simply revert to baseline (brief toast/flash)?
                uint16_t vs_base_sad[kNumTiles];
                luma_tile_sad(stable_anchor_, baseline_luma_, vs_base_sad, cfg_.deadband);
                TileSadSummary base_sum = summarize_tile_sads(vs_base_sad, osc_mask_, static_raw_thresh);

                if (!is_changed_from_summary(base_sum)) {
                    state_ = RescanState::IDLE;
                    dec.state = state_;
                    dec.should_trigger_ocr = false;
                    dec.recommended_poll_ms = 40;
                } else {
                    state_ = RescanState::TRIGGER_OCR;
                    dec.state = state_;
                    dec.should_trigger_ocr = true;
                    dec.recommended_poll_ms = 40;
                }
            } else {
                dec.state = RescanState::STABILIZING;
                dec.recommended_poll_ms = 16;
            }
            push_history(luma);
            return dec;
        }
    }

    return dec;
}

RescanDecision AutoRescanStateMachine::process_rgba(
    const uint8_t* rgba, int32_t row_stride, int32_t pixel_stride,
    int32_t img_w, int32_t img_h,
    int32_t roi_x, int32_t roi_y, int32_t roi_w, int32_t roi_h,
    int64_t timestamp_ns) {
    roi_rgba_to_luma_tile_sad(
        rgba, row_stride, pixel_stride, img_w, img_h,
        roi_x, roi_y, roi_w, roi_h,
        scratch_luma_, nullptr, nullptr, cfg_.deadband);
    return process_luma(scratch_luma_, timestamp_ns);
}

}  // namespace gaku
