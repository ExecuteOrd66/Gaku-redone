#include "gaku_native/ocr_preproc.h"
#include "gaku_native/mca_markers.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) && defined(__SSE2__)
#include <emmintrin.h>
#endif

namespace gaku {

namespace {

constexpr int32_t kStackMaxW = 1024;

// Precomputes horizontal bilinear byte offsets (pixel_index * 4) and fractional weight wx.
static void build_bilinear_x_lut(
    int32_t src_w, int32_t dst_w,
    int32_t* GAKU_RESTRICT x0_off,
    int32_t* GAKU_RESTRICT x1_off,
    float* GAKU_RESTRICT wx_arr) {
    const float scale_x = static_cast<float>(src_w) / static_cast<float>(dst_w);
    const int32_t max_x = src_w - 1;
    for (int32_t dx = 0; dx < dst_w; ++dx) {
        float fx = (static_cast<float>(dx) + 0.5f) * scale_x - 0.5f;
        if (fx < 0.0f) fx = 0.0f;
        int32_t ix0 = static_cast<int32_t>(fx);
        int32_t ix1 = ix0 + 1;
        float wx = fx - static_cast<float>(ix0);
        if (ix0 >= max_x) {
            ix0 = max_x;
            ix1 = max_x;
            wx = 0.0f;
        }
        x0_off[dx] = ix0 * 4;
        x1_off[dx] = ix1 * 4;
        wx_arr[dx] = wx;
    }
}

// Fast 1:1 row converter: RGBA8888 -> BGR float32 NHWC with pre-folded FMA (x * scale + bias).
// Optimized via llvm-mca: uses post-increment src/dst pointers so ARM64 emits ld4/st3 post-inc
// with zero per-iteration index recomputation.
static void convert_row_1to1_nhwc(
    const uint8_t* GAKU_RESTRICT src,
    float* GAKU_RESTRICT dst,
    int32_t width,
    float sb, float sg, float sr,
    float bb, float bg, float br) {
    int32_t rem = width;
#if defined(__aarch64__)
    const float32x4_t vsb = vdupq_n_f32(sb);
    const float32x4_t vsg = vdupq_n_f32(sg);
    const float32x4_t vsr = vdupq_n_f32(sr);
    const float32x4_t vbb = vdupq_n_f32(bb);
    const float32x4_t vbg = vdupq_n_f32(bg);
    const float32x4_t vbr = vdupq_n_f32(br);

    for (; rem >= 16; rem -= 16) {
        GAKU_MCA_BEGIN("ocr_preproc_1to1_nhwc_neon");
        uint8x16x4_t px = vld4q_u8(src);
        src += 64;

        uint16x8_t r_lo = vmovl_u8(vget_low_u8(px.val[0]));
        uint16x8_t g_lo = vmovl_u8(vget_low_u8(px.val[1]));
        uint16x8_t b_lo = vmovl_u8(vget_low_u8(px.val[2]));
        uint16x8_t r_hi = vmovl_u8(vget_high_u8(px.val[0]));
        uint16x8_t g_hi = vmovl_u8(vget_high_u8(px.val[1]));
        uint16x8_t b_hi = vmovl_u8(vget_high_u8(px.val[2]));

        float32x4x3_t o0;
        o0.val[0] = vfmaq_f32(vbb, vcvtq_f32_u32(vmovl_u16(vget_low_u16(b_lo))), vsb);
        o0.val[1] = vfmaq_f32(vbg, vcvtq_f32_u32(vmovl_u16(vget_low_u16(g_lo))), vsg);
        o0.val[2] = vfmaq_f32(vbr, vcvtq_f32_u32(vmovl_u16(vget_low_u16(r_lo))), vsr);
        vst3q_f32(dst, o0);

        float32x4x3_t o1;
        o1.val[0] = vfmaq_f32(vbb, vcvtq_f32_u32(vmovl_u16(vget_high_u16(b_lo))), vsb);
        o1.val[1] = vfmaq_f32(vbg, vcvtq_f32_u32(vmovl_u16(vget_high_u16(g_lo))), vsg);
        o1.val[2] = vfmaq_f32(vbr, vcvtq_f32_u32(vmovl_u16(vget_high_u16(r_lo))), vsr);
        vst3q_f32(dst + 12, o1);

        float32x4x3_t o2;
        o2.val[0] = vfmaq_f32(vbb, vcvtq_f32_u32(vmovl_u16(vget_low_u16(b_hi))), vsb);
        o2.val[1] = vfmaq_f32(vbg, vcvtq_f32_u32(vmovl_u16(vget_low_u16(g_hi))), vsg);
        o2.val[2] = vfmaq_f32(vbr, vcvtq_f32_u32(vmovl_u16(vget_low_u16(r_hi))), vsr);
        vst3q_f32(dst + 24, o2);

        float32x4x3_t o3;
        o3.val[0] = vfmaq_f32(vbb, vcvtq_f32_u32(vmovl_u16(vget_high_u16(b_hi))), vsb);
        o3.val[1] = vfmaq_f32(vbg, vcvtq_f32_u32(vmovl_u16(vget_high_u16(g_hi))), vsg);
        o3.val[2] = vfmaq_f32(vbr, vcvtq_f32_u32(vmovl_u16(vget_high_u16(r_hi))), vsr);
        vst3q_f32(dst + 36, o3);
        dst += 48;
        GAKU_MCA_END("ocr_preproc_1to1_nhwc_neon");
    }
#elif defined(__x86_64__) && defined(__SSE2__)
    const __m128 vsb = _mm_set1_ps(sb);
    const __m128 vsg = _mm_set1_ps(sg);
    const __m128 vsr = _mm_set1_ps(sr);
    const __m128 vbb = _mm_set1_ps(bb);
    const __m128 vbg = _mm_set1_ps(bg);
    const __m128 vbr = _mm_set1_ps(br);
    const __m128i m_byte = _mm_set1_epi32(0xFF);

    for (; rem >= 4; rem -= 4) {
        GAKU_MCA_BEGIN("ocr_preproc_1to1_nhwc_sse2");
        __m128i p = _mm_loadu_si128(reinterpret_cast<const __m128i*>(src));
        src += 16;
        __m128 fr = _mm_cvtepi32_ps(_mm_and_si128(p, m_byte));
        __m128 fg = _mm_cvtepi32_ps(_mm_and_si128(_mm_srli_epi32(p, 8), m_byte));
        __m128 fb = _mm_cvtepi32_ps(_mm_and_si128(_mm_srli_epi32(p, 16), m_byte));

        fb = _mm_add_ps(_mm_mul_ps(fb, vsb), vbb);
        fg = _mm_add_ps(_mm_mul_ps(fg, vsg), vbg);
        fr = _mm_add_ps(_mm_mul_ps(fr, vsr), vbr);

        alignas(16) float tb[4], tg[4], tr[4];
        _mm_store_ps(tb, fb);
        _mm_store_ps(tg, fg);
        _mm_store_ps(tr, fr);

        dst[0] = tb[0]; dst[1] = tg[0]; dst[2]  = tr[0];
        dst[3] = tb[1]; dst[4] = tg[1]; dst[5]  = tr[1];
        dst[6] = tb[2]; dst[7] = tg[2]; dst[8]  = tr[2];
        dst[9] = tb[3]; dst[10] = tg[3]; dst[11] = tr[3];
        dst += 12;
        GAKU_MCA_END("ocr_preproc_1to1_nhwc_sse2");
    }
#endif
    for (; rem > 0; --rem) {
        dst[0] = static_cast<float>(src[2]) * sb + bb;
        dst[1] = static_cast<float>(src[1]) * sg + bg;
        dst[2] = static_cast<float>(src[0]) * sr + br;
        src += 4;
        dst += 3;
    }
}

// Fused bilinear row resize + RGBA8888 -> BGR + pre-folded FMA into float32 NHWC.
// Optimized via llvm-mca: loads 4 corners directly into 4 uint32x4_t registers (zero stack
// gather array, zero store-to-load forwarding hazard, zero NEON register spills!), extracts
// channels via bitwise shift+mask -> direct u32->f32 -> 4x FMA -> vst3q_f32.
static void resize_row_bilinear_nhwc(
    const uint8_t* GAKU_RESTRICT row0,
    const uint8_t* GAKU_RESTRICT row1,
    float wy,
    const int32_t* GAKU_RESTRICT x0_off,
    const int32_t* GAKU_RESTRICT x1_off,
    const float* GAKU_RESTRICT wx_arr,
    float* GAKU_RESTRICT dst,
    int32_t dst_valid_w,
    float sb, float sg, float sr,
    float bb, float bg, float br) {
    int32_t dx = 0;

#if defined(__aarch64__)
    const float32x4_t vwy = vdupq_n_f32(wy);
    const float32x4_t vsb = vdupq_n_f32(sb);
    const float32x4_t vsg = vdupq_n_f32(sg);
    const float32x4_t vsr = vdupq_n_f32(sr);
    const float32x4_t vbb = vdupq_n_f32(bb);
    const float32x4_t vbg = vdupq_n_f32(bg);
    const float32x4_t vbr = vdupq_n_f32(br);
    const uint32x4_t  vmask = vdupq_n_u32(0xFFu);

    for (; dx + 4 <= dst_valid_w; dx += 4) {
        GAKU_MCA_BEGIN("ocr_preproc_bilinear_nhwc_neon");
        const int32_t a0 = x0_off[dx + 0], b0 = x1_off[dx + 0];
        const int32_t a1 = x0_off[dx + 1], b1 = x1_off[dx + 1];
        const int32_t a2 = x0_off[dx + 2], b2 = x1_off[dx + 2];
        const int32_t a3 = x0_off[dx + 3], b3 = x1_off[dx + 3];

        // Direct lane loads into 4 NEON registers (ZERO stack gather, ZERO store-forward stall!)
        uint32x4_t v00 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + a0), vdupq_n_u32(0), 0);
        v00 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + a1), v00, 1);
        v00 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + a2), v00, 2);
        v00 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + a3), v00, 3);

        uint32x4_t v01 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + b0), vdupq_n_u32(0), 0);
        v01 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + b1), v01, 1);
        v01 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + b2), v01, 2);
        v01 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row0 + b3), v01, 3);

        uint32x4_t v10 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + a0), vdupq_n_u32(0), 0);
        v10 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + a1), v10, 1);
        v10 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + a2), v10, 2);
        v10 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + a3), v10, 3);

        uint32x4_t v11 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + b0), vdupq_n_u32(0), 0);
        v11 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + b1), v11, 1);
        v11 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + b2), v11, 2);
        v11 = vld1q_lane_u32(reinterpret_cast<const uint32_t*>(row1 + b3), v11, 3);

        const float32x4_t vwx = vld1q_f32(wx_arr + dx);

        auto interp_ch = [&](uint32x4_t c00, uint32x4_t c01, uint32x4_t c10, uint32x4_t c11,
                             float32x4_t vscale, float32x4_t vbias) -> float32x4_t {
            float32x4_t f00 = vcvtq_f32_u32(c00);
            float32x4_t f01 = vcvtq_f32_u32(c01);
            float32x4_t f10 = vcvtq_f32_u32(c10);
            float32x4_t f11 = vcvtq_f32_u32(c11);
            float32x4_t top = vfmaq_f32(f00, vwx, vsubq_f32(f01, f00));
            float32x4_t bot = vfmaq_f32(f10, vwx, vsubq_f32(f11, f10));
            float32x4_t val = vfmaq_f32(top, vwy, vsubq_f32(bot, top));
            return vfmaq_f32(vbias, val, vscale);
        };

        float32x4x3_t out;
        // B (bits 16..23)
        out.val[0] = interp_ch(
            vandq_u32(vshrq_n_u32(v00, 16), vmask),
            vandq_u32(vshrq_n_u32(v01, 16), vmask),
            vandq_u32(vshrq_n_u32(v10, 16), vmask),
            vandq_u32(vshrq_n_u32(v11, 16), vmask), vsb, vbb);
        // G (bits 8..15)
        out.val[1] = interp_ch(
            vandq_u32(vshrq_n_u32(v00, 8), vmask),
            vandq_u32(vshrq_n_u32(v01, 8), vmask),
            vandq_u32(vshrq_n_u32(v10, 8), vmask),
            vandq_u32(vshrq_n_u32(v11, 8), vmask), vsg, vbg);
        // R (bits 0..7)
        out.val[2] = interp_ch(
            vandq_u32(v00, vmask),
            vandq_u32(v01, vmask),
            vandq_u32(v10, vmask),
            vandq_u32(v11, vmask), vsr, vbr);

        vst3q_f32(dst + dx * 3, out);
        GAKU_MCA_END("ocr_preproc_bilinear_nhwc_neon");
    }
#elif defined(__x86_64__) && defined(__SSE2__)
    const __m128 vwy = _mm_set1_ps(wy);
    const __m128 vsb = _mm_set1_ps(sb);
    const __m128 vsg = _mm_set1_ps(sg);
    const __m128 vsr = _mm_set1_ps(sr);
    const __m128 vbb = _mm_set1_ps(bb);
    const __m128 vbg = _mm_set1_ps(bg);
    const __m128 vbr = _mm_set1_ps(br);
    const __m128i m_byte = _mm_set1_epi32(0xFF);

    for (; dx + 4 <= dst_valid_w; dx += 4) {
        GAKU_MCA_BEGIN("ocr_preproc_bilinear_nhwc_sse2");
        const int32_t a0 = x0_off[dx + 0], b0 = x1_off[dx + 0];
        const int32_t a1 = x0_off[dx + 1], b1 = x1_off[dx + 1];
        const int32_t a2 = x0_off[dx + 2], b2 = x1_off[dx + 2];
        const int32_t a3 = x0_off[dx + 3], b3 = x1_off[dx + 3];

        auto load4_u32 = [](const uint8_t* base, int32_t o0, int32_t o1, int32_t o2, int32_t o3) -> __m128i {
            int32_t w0, w1, w2, w3;
            std::memcpy(&w0, base + o0, 4);
            std::memcpy(&w1, base + o1, 4);
            std::memcpy(&w2, base + o2, 4);
            std::memcpy(&w3, base + o3, 4);
            return _mm_set_epi32(w3, w2, w1, w0);
        };

        __m128i v00 = load4_u32(row0, a0, a1, a2, a3);
        __m128i v01 = load4_u32(row0, b0, b1, b2, b3);
        __m128i v10 = load4_u32(row1, a0, a1, a2, a3);
        __m128i v11 = load4_u32(row1, b0, b1, b2, b3);
        __m128 vwx = _mm_loadu_ps(wx_arr + dx);

        auto interp_ch = [&](int shift, __m128 vscale, __m128 vbias) -> __m128 {
            __m128 f00 = _mm_cvtepi32_ps(_mm_and_si128(_mm_srli_epi32(v00, shift), m_byte));
            __m128 f01 = _mm_cvtepi32_ps(_mm_and_si128(_mm_srli_epi32(v01, shift), m_byte));
            __m128 f10 = _mm_cvtepi32_ps(_mm_and_si128(_mm_srli_epi32(v10, shift), m_byte));
            __m128 f11 = _mm_cvtepi32_ps(_mm_and_si128(_mm_srli_epi32(v11, shift), m_byte));
            __m128 top = _mm_add_ps(f00, _mm_mul_ps(vwx, _mm_sub_ps(f01, f00)));
            __m128 bot = _mm_add_ps(f10, _mm_mul_ps(vwx, _mm_sub_ps(f11, f10)));
            __m128 val = _mm_add_ps(top, _mm_mul_ps(vwy, _mm_sub_ps(bot, top)));
            return _mm_add_ps(_mm_mul_ps(val, vscale), vbias);
        };

        alignas(16) float tb[4], tg[4], tr[4];
        _mm_store_ps(tb, interp_ch(16, vsb, vbb));
        _mm_store_ps(tg, interp_ch(8,  vsg, vbg));
        _mm_store_ps(tr, interp_ch(0,  vsr, vbr));

        float* d = dst + dx * 3;
        d[0] = tb[0]; d[1] = tg[0]; d[2]  = tr[0];
        d[3] = tb[1]; d[4] = tg[1]; d[5]  = tr[1];
        d[6] = tb[2]; d[7] = tg[2]; d[8]  = tr[2];
        d[9] = tb[3]; d[10] = tg[3]; d[11] = tr[3];
        GAKU_MCA_END("ocr_preproc_bilinear_nhwc_sse2");
    }
#endif

    for (; dx < dst_valid_w; ++dx) {
        const uint8_t* p00 = row0 + x0_off[dx];
        const uint8_t* p01 = row0 + x1_off[dx];
        const uint8_t* p10 = row1 + x0_off[dx];
        const uint8_t* p11 = row1 + x1_off[dx];
        const float wx = wx_arr[dx];

        auto interp = [&](int c) -> float {
            float top = static_cast<float>(p00[c]) + wx * (static_cast<float>(p01[c]) - static_cast<float>(p00[c]));
            float bot = static_cast<float>(p10[c]) + wx * (static_cast<float>(p11[c]) - static_cast<float>(p10[c]));
            return top + wy * (bot - top);
        };

        float* d = dst + dx * 3;
        d[0] = interp(2) * sb + bb;
        d[1] = interp(1) * sg + bg;
        d[2] = interp(0) * sr + br;
    }
}

static void rgba_resize_norm_nhwc_impl(
    const uint8_t* GAKU_RESTRICT src_rgba,
    int32_t src_stride_bytes,
    int32_t src_x, int32_t src_y, int32_t src_w, int32_t src_h,
    float* GAKU_RESTRICT dst_nhwc,
    int32_t dst_w, int32_t dst_h,
    int32_t dst_valid_w, int32_t dst_valid_h,
    float sb, float sg, float sr,
    float bb, float bg, float br) {
    if (!src_rgba || !dst_nhwc || src_w <= 0 || src_h <= 0 ||
        dst_w <= 0 || dst_h <= 0 || dst_valid_w <= 0 || dst_valid_h <= 0) {
        return;
    }

    dst_valid_w = std::min(dst_valid_w, dst_w);
    dst_valid_h = std::min(dst_valid_h, dst_h);

    const uint8_t* roi_base = src_rgba + static_cast<int64_t>(src_y) * src_stride_bytes + src_x * 4;

    if (src_w == dst_valid_w && src_h == dst_valid_h) {
        for (int32_t dy = 0; dy < dst_valid_h; ++dy) {
            const uint8_t* src_row = roi_base + static_cast<int64_t>(dy) * src_stride_bytes;
            float* dst_row = dst_nhwc + static_cast<int64_t>(dy) * dst_w * 3;
            convert_row_1to1_nhwc(src_row, dst_row, dst_valid_w, sb, sg, sr, bb, bg, br);
            if (dst_valid_w < dst_w) {
                std::memset(dst_row + dst_valid_w * 3, 0,
                            static_cast<size_t>(dst_w - dst_valid_w) * 3 * sizeof(float));
            }
        }
    } else {
        int32_t stack_x0[kStackMaxW];
        int32_t stack_x1[kStackMaxW];
        float   stack_wx[kStackMaxW];
        std::vector<int32_t> heap_x0, heap_x1;
        std::vector<float>   heap_wx;

        int32_t* x0_off = stack_x0;
        int32_t* x1_off = stack_x1;
        float*   wx_arr = stack_wx;
        if (dst_valid_w > kStackMaxW) {
            heap_x0.resize(dst_valid_w);
            heap_x1.resize(dst_valid_w);
            heap_wx.resize(dst_valid_w);
            x0_off = heap_x0.data();
            x1_off = heap_x1.data();
            wx_arr = heap_wx.data();
        }
        build_bilinear_x_lut(src_w, dst_valid_w, x0_off, x1_off, wx_arr);

        const float scale_y = static_cast<float>(src_h) / static_cast<float>(dst_valid_h);
        const int32_t max_y = src_h - 1;

        for (int32_t dy = 0; dy < dst_valid_h; ++dy) {
            float fy = (static_cast<float>(dy) + 0.5f) * scale_y - 0.5f;
            if (fy < 0.0f) fy = 0.0f;
            int32_t iy0 = static_cast<int32_t>(fy);
            int32_t iy1 = iy0 + 1;
            float wy = fy - static_cast<float>(iy0);
            if (iy0 >= max_y) {
                iy0 = max_y;
                iy1 = max_y;
                wy = 0.0f;
            }
            const uint8_t* row0 = roi_base + static_cast<int64_t>(iy0) * src_stride_bytes;
            const uint8_t* row1 = roi_base + static_cast<int64_t>(iy1) * src_stride_bytes;
            float* dst_row = dst_nhwc + static_cast<int64_t>(dy) * dst_w * 3;

            resize_row_bilinear_nhwc(
                row0, row1, wy, x0_off, x1_off, wx_arr,
                dst_row, dst_valid_w, sb, sg, sr, bb, bg, br);

            if (dst_valid_w < dst_w) {
                std::memset(dst_row + dst_valid_w * 3, 0,
                            static_cast<size_t>(dst_w - dst_valid_w) * 3 * sizeof(float));
            }
        }
    }

    if (dst_valid_h < dst_h) {
        std::memset(dst_nhwc + static_cast<int64_t>(dst_valid_h) * dst_w * 3, 0,
                    static_cast<size_t>(dst_h - dst_valid_h) * dst_w * 3 * sizeof(float));
    }
}

static void rgba_resize_norm_nchw_impl(
    const uint8_t* GAKU_RESTRICT src_rgba,
    int32_t src_stride_bytes,
    int32_t src_x, int32_t src_y, int32_t src_w, int32_t src_h,
    float* GAKU_RESTRICT dst_nchw,
    int32_t dst_w, int32_t dst_h,
    int32_t dst_valid_w, int32_t dst_valid_h,
    float sb, float sg, float sr,
    float bb, float bg, float br) {
    if (!src_rgba || !dst_nchw || src_w <= 0 || src_h <= 0 ||
        dst_w <= 0 || dst_h <= 0 || dst_valid_w <= 0 || dst_valid_h <= 0) {
        return;
    }

    dst_valid_w = std::min(dst_valid_w, dst_w);
    dst_valid_h = std::min(dst_valid_h, dst_h);

    const size_t plane = static_cast<size_t>(dst_w) * static_cast<size_t>(dst_h);
    float* dst_b = dst_nchw;
    float* dst_g = dst_nchw + plane;
    float* dst_r = dst_nchw + 2 * plane;

    const uint8_t* roi_base = src_rgba + static_cast<int64_t>(src_y) * src_stride_bytes + src_x * 4;

    int32_t stack_x0[kStackMaxW];
    int32_t stack_x1[kStackMaxW];
    float   stack_wx[kStackMaxW];
    std::vector<int32_t> heap_x0, heap_x1;
    std::vector<float>   heap_wx;
    int32_t* x0_off = stack_x0;
    int32_t* x1_off = stack_x1;
    float*   wx_arr = stack_wx;
    if (dst_valid_w > kStackMaxW) {
        heap_x0.resize(dst_valid_w);
        heap_x1.resize(dst_valid_w);
        heap_wx.resize(dst_valid_w);
        x0_off = heap_x0.data();
        x1_off = heap_x1.data();
        wx_arr = heap_wx.data();
    }
    build_bilinear_x_lut(src_w, dst_valid_w, x0_off, x1_off, wx_arr);

    const float scale_y = static_cast<float>(src_h) / static_cast<float>(dst_valid_h);
    const int32_t max_y = src_h - 1;

    for (int32_t dy = 0; dy < dst_valid_h; ++dy) {
        float fy = (static_cast<float>(dy) + 0.5f) * scale_y - 0.5f;
        if (fy < 0.0f) fy = 0.0f;
        int32_t iy0 = static_cast<int32_t>(fy);
        int32_t iy1 = iy0 + 1;
        float wy = fy - static_cast<float>(iy0);
        if (iy0 >= max_y) {
            iy0 = max_y;
            iy1 = max_y;
            wy = 0.0f;
        }
        const uint8_t* row0 = roi_base + static_cast<int64_t>(iy0) * src_stride_bytes;
        const uint8_t* row1 = roi_base + static_cast<int64_t>(iy1) * src_stride_bytes;

        const size_t row_off = static_cast<size_t>(dy) * dst_w;
        float* rb = dst_b + row_off;
        float* rg = dst_g + row_off;
        float* rr = dst_r + row_off;

        for (int32_t dx = 0; dx < dst_valid_w; ++dx) {
            const uint8_t* p00 = row0 + x0_off[dx];
            const uint8_t* p01 = row0 + x1_off[dx];
            const uint8_t* p10 = row1 + x0_off[dx];
            const uint8_t* p11 = row1 + x1_off[dx];
            const float wx = wx_arr[dx];

            auto interp = [&](int c) -> float {
                float top = static_cast<float>(p00[c]) + wx * (static_cast<float>(p01[c]) - static_cast<float>(p00[c]));
                float bot = static_cast<float>(p10[c]) + wx * (static_cast<float>(p11[c]) - static_cast<float>(p10[c]));
                return top + wy * (bot - top);
            };
            rb[dx] = interp(2) * sb + bb;
            rg[dx] = interp(1) * sg + bg;
            rr[dx] = interp(0) * sr + br;
        }
        if (dst_valid_w < dst_w) {
            const size_t pad = static_cast<size_t>(dst_w - dst_valid_w) * sizeof(float);
            std::memset(rb + dst_valid_w, 0, pad);
            std::memset(rg + dst_valid_w, 0, pad);
            std::memset(rr + dst_valid_w, 0, pad);
        }
    }
    if (dst_valid_h < dst_h) {
        const size_t rem_off = static_cast<size_t>(dst_valid_h) * dst_w;
        const size_t rem_bytes = static_cast<size_t>(dst_h - dst_valid_h) * dst_w * sizeof(float);
        std::memset(dst_b + rem_off, 0, rem_bytes);
        std::memset(dst_g + rem_off, 0, rem_bytes);
        std::memset(dst_r + rem_off, 0, rem_bytes);
    }
}

}  // namespace

void det_rgba_to_bgr_norm_nhwc(
    const uint8_t* src_rgba, int32_t src_stride_bytes,
    int32_t src_x, int32_t src_y, int32_t src_w, int32_t src_h,
    float* dst_nhwc, int32_t dst_w, int32_t dst_h,
    int32_t dst_valid_w, int32_t dst_valid_h) {
    rgba_resize_norm_nhwc_impl(
        src_rgba, src_stride_bytes, src_x, src_y, src_w, src_h,
        dst_nhwc, dst_w, dst_h, dst_valid_w, dst_valid_h,
        kDetScaleB, kDetScaleG, kDetScaleR,
        kDetBiasB, kDetBiasG, kDetBiasR);
}

void det_rgba_to_bgr_norm_nchw(
    const uint8_t* src_rgba, int32_t src_stride_bytes,
    int32_t src_x, int32_t src_y, int32_t src_w, int32_t src_h,
    float* dst_nchw, int32_t dst_w, int32_t dst_h,
    int32_t dst_valid_w, int32_t dst_valid_h) {
    rgba_resize_norm_nchw_impl(
        src_rgba, src_stride_bytes, src_x, src_y, src_w, src_h,
        dst_nchw, dst_w, dst_h, dst_valid_w, dst_valid_h,
        kDetScaleB, kDetScaleG, kDetScaleR,
        kDetBiasB, kDetBiasG, kDetBiasR);
}

void rec_rgba_to_bgr_norm_nhwc(
    const uint8_t* src_rgba, int32_t src_stride_bytes,
    int32_t src_x, int32_t src_y, int32_t src_w, int32_t src_h,
    float* dst_nhwc, int32_t rec_w, int32_t rec_h, int32_t dst_valid_w) {
    rgba_resize_norm_nhwc_impl(
        src_rgba, src_stride_bytes, src_x, src_y, src_w, src_h,
        dst_nhwc, rec_w, rec_h, dst_valid_w, rec_h,
        kRecScale, kRecScale, kRecScale,
        kRecBias, kRecBias, kRecBias);
}

void rec_rgba_to_bgr_norm_nchw(
    const uint8_t* src_rgba, int32_t src_stride_bytes,
    int32_t src_x, int32_t src_y, int32_t src_w, int32_t src_h,
    float* dst_nchw, int32_t rec_w, int32_t rec_h, int32_t dst_valid_w) {
    rgba_resize_norm_nchw_impl(
        src_rgba, src_stride_bytes, src_x, src_y, src_w, src_h,
        dst_nchw, rec_w, rec_h, dst_valid_w, rec_h,
        kRecScale, kRecScale, kRecScale,
        kRecBias, kRecBias, kRecBias);
}

}  // namespace gaku
