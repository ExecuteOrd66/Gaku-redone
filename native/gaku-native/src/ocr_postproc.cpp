#include "gaku_native/ocr_postproc.h"
#include "gaku_native/mca_markers.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) && defined(__SSE2__)
#include <emmintrin.h>
#endif

namespace gaku {

void ctc_row_argmax_f32(const float* GAKU_RESTRICT row, int32_t K, int32_t* out_idx, float* out_val) {
    if (!row || K <= 0) {
        if (out_idx) *out_idx = 0;
        if (out_val) *out_val = -std::numeric_limits<float>::infinity();
        return;
    }

    int32_t best_idx = 0;
    float   best_val = row[0];
    int32_t c = 0;

#if defined(__aarch64__)
    if (K >= 16) {
        static const uint32_t kOff0[4] = {0, 1, 2, 3};
        static const uint32_t kOff1[4] = {4, 5, 6, 7};
        static const uint32_t kOff2[4] = {8, 9, 10, 11};
        static const uint32_t kOff3[4] = {12, 13, 14, 15};

        float32x4_t vmax0 = vld1q_f32(row + 0);
        float32x4_t vmax1 = vld1q_f32(row + 4);
        float32x4_t vmax2 = vld1q_f32(row + 8);
        float32x4_t vmax3 = vld1q_f32(row + 12);

        // llvm-mca optimization: track ONE shared block-base vector `vbase` instead of 4
        // independent `vcur0..3` vectors, cutting 3 ASIMD `add.4s` ops/iter from the hot loop!
        uint32x4_t vidx0 = vdupq_n_u32(0);
        uint32x4_t vidx1 = vdupq_n_u32(0);
        uint32x4_t vidx2 = vdupq_n_u32(0);
        uint32x4_t vidx3 = vdupq_n_u32(0);

        const uint32x4_t vstep = vdupq_n_u32(16);
        uint32x4_t vbase = vstep;

        c = 16;
        for (; c + 16 <= K; c += 16) {
            GAKU_MCA_BEGIN("ctc_argmax_4x_neon");
            float32x4_t v0 = vld1q_f32(row + c + 0);
            float32x4_t v1 = vld1q_f32(row + c + 4);
            float32x4_t v2 = vld1q_f32(row + c + 8);
            float32x4_t v3 = vld1q_f32(row + c + 12);

            uint32x4_t m0 = vcgtq_f32(v0, vmax0);
            uint32x4_t m1 = vcgtq_f32(v1, vmax1);
            uint32x4_t m2 = vcgtq_f32(v2, vmax2);
            uint32x4_t m3 = vcgtq_f32(v3, vmax3);

            vmax0 = vbslq_f32(m0, v0, vmax0);
            vmax1 = vbslq_f32(m1, v1, vmax1);
            vmax2 = vbslq_f32(m2, v2, vmax2);
            vmax3 = vbslq_f32(m3, v3, vmax3);

            vidx0 = vbslq_u32(m0, vbase, vidx0);
            vidx1 = vbslq_u32(m1, vbase, vidx1);
            vidx2 = vbslq_u32(m2, vbase, vidx2);
            vidx3 = vbslq_u32(m3, vbase, vidx3);

            vbase = vaddq_u32(vbase, vstep);
            GAKU_MCA_END("ctc_argmax_4x_neon");
        }

        // Add constant per-lane offsets ONCE after the loop.
        vidx0 = vaddq_u32(vidx0, vld1q_u32(kOff0));
        vidx1 = vaddq_u32(vidx1, vld1q_u32(kOff1));
        vidx2 = vaddq_u32(vidx2, vld1q_u32(kOff2));
        vidx3 = vaddq_u32(vidx3, vld1q_u32(kOff3));

        alignas(16) float vals[16];
        alignas(16) uint32_t idxs[16];
        vst1q_f32(vals + 0,  vmax0);
        vst1q_f32(vals + 4,  vmax1);
        vst1q_f32(vals + 8,  vmax2);
        vst1q_f32(vals + 12, vmax3);
        vst1q_u32(idxs + 0,  vidx0);
        vst1q_u32(idxs + 4,  vidx1);
        vst1q_u32(idxs + 8,  vidx2);
        vst1q_u32(idxs + 12, vidx3);

        best_val = vals[0];
        best_idx = static_cast<int32_t>(idxs[0]);
        for (int32_t i = 1; i < 16; ++i) {
            const float v = vals[i];
            const int32_t idx = static_cast<int32_t>(idxs[i]);
            if (v > best_val || (v == best_val && idx < best_idx)) {
                best_val = v;
                best_idx = idx;
            }
        }
    }
#elif defined(__x86_64__) && defined(__SSE2__)
    if (K >= 16) {
        __m128 vmax0 = _mm_loadu_ps(row + 0);
        __m128 vmax1 = _mm_loadu_ps(row + 4);
        __m128 vmax2 = _mm_loadu_ps(row + 8);
        __m128 vmax3 = _mm_loadu_ps(row + 12);

        // Single shared block-base register cuts 3 paddd instructions/iter on Skylake too!
        __m128i vidx0 = _mm_setzero_si128();
        __m128i vidx1 = _mm_setzero_si128();
        __m128i vidx2 = _mm_setzero_si128();
        __m128i vidx3 = _mm_setzero_si128();

        const __m128i vstep = _mm_set1_epi32(16);
        __m128i vbase = vstep;

        c = 16;
        for (; c + 16 <= K; c += 16) {
            GAKU_MCA_BEGIN("ctc_argmax_4x_sse2");
            __m128 v0 = _mm_loadu_ps(row + c + 0);
            __m128 v1 = _mm_loadu_ps(row + c + 4);
            __m128 v2 = _mm_loadu_ps(row + c + 8);
            __m128 v3 = _mm_loadu_ps(row + c + 12);

            __m128 m0 = _mm_cmpgt_ps(v0, vmax0);
            __m128 m1 = _mm_cmpgt_ps(v1, vmax1);
            __m128 m2 = _mm_cmpgt_ps(v2, vmax2);
            __m128 m3 = _mm_cmpgt_ps(v3, vmax3);

            vmax0 = _mm_or_ps(_mm_and_ps(m0, v0), _mm_andnot_ps(m0, vmax0));
            vmax1 = _mm_or_ps(_mm_and_ps(m1, v1), _mm_andnot_ps(m1, vmax1));
            vmax2 = _mm_or_ps(_mm_and_ps(m2, v2), _mm_andnot_ps(m2, vmax2));
            vmax3 = _mm_or_ps(_mm_and_ps(m3, v3), _mm_andnot_ps(m3, vmax3));

            __m128i mi0 = _mm_castps_si128(m0);
            __m128i mi1 = _mm_castps_si128(m1);
            __m128i mi2 = _mm_castps_si128(m2);
            __m128i mi3 = _mm_castps_si128(m3);

            vidx0 = _mm_or_si128(_mm_and_si128(mi0, vbase), _mm_andnot_si128(mi0, vidx0));
            vidx1 = _mm_or_si128(_mm_and_si128(mi1, vbase), _mm_andnot_si128(mi1, vidx1));
            vidx2 = _mm_or_si128(_mm_and_si128(mi2, vbase), _mm_andnot_si128(mi2, vidx2));
            vidx3 = _mm_or_si128(_mm_and_si128(mi3, vbase), _mm_andnot_si128(mi3, vidx3));

            vbase = _mm_add_epi32(vbase, vstep);
            GAKU_MCA_END("ctc_argmax_4x_sse2");
        }

        vidx0 = _mm_add_epi32(vidx0, _mm_set_epi32(3, 2, 1, 0));
        vidx1 = _mm_add_epi32(vidx1, _mm_set_epi32(7, 6, 5, 4));
        vidx2 = _mm_add_epi32(vidx2, _mm_set_epi32(11, 10, 9, 8));
        vidx3 = _mm_add_epi32(vidx3, _mm_set_epi32(15, 14, 13, 12));

        alignas(16) float vals[16];
        alignas(16) int32_t idxs[16];
        _mm_store_ps(vals + 0,  vmax0);
        _mm_store_ps(vals + 4,  vmax1);
        _mm_store_ps(vals + 8,  vmax2);
        _mm_store_ps(vals + 12, vmax3);
        _mm_store_si128(reinterpret_cast<__m128i*>(idxs + 0),  vidx0);
        _mm_store_si128(reinterpret_cast<__m128i*>(idxs + 4),  vidx1);
        _mm_store_si128(reinterpret_cast<__m128i*>(idxs + 8),  vidx2);
        _mm_store_si128(reinterpret_cast<__m128i*>(idxs + 12), vidx3);

        best_val = vals[0];
        best_idx = idxs[0];
        for (int32_t i = 1; i < 16; ++i) {
            if (vals[i] > best_val || (vals[i] == best_val && idxs[i] < best_idx)) {
                best_val = vals[i];
                best_idx = idxs[i];
            }
        }
    }
#endif

    for (; c < K; ++c) {
        const float v = row[c];
        if (v > best_val) {
            best_val = v;
            best_idx = c;
        }
    }

    if (out_idx) *out_idx = best_idx;
    if (out_val) *out_val = best_val;
}

int32_t ctc_row_topk_f32(
    const float* GAKU_RESTRICT row,
    int32_t K,
    int32_t top_k,
    float min_prob,
    int32_t* GAKU_RESTRICT out_idx,
    float* GAKU_RESTRICT out_prob) {
    if (!row || K <= 1 || top_k <= 0 || !out_idx || !out_prob) return 0;
    if (top_k > kCtcMaxTopK) top_k = kCtcMaxTopK;

    int32_t top_i[kCtcMaxTopK];
    float   top_p[kCtcMaxTopK];
    for (int32_t j = 0; j < top_k; ++j) {
        top_i[j] = -1;
        top_p[j] = -1.0f;
    }

    float block_thresh = min_prob;
    auto consider = [&](int32_t idx, float v) {
        if (v < min_prob || v <= top_p[top_k - 1]) return;
        int32_t j = top_k - 1;
        while (j > 0 && top_p[j - 1] < v) {
            top_p[j] = top_p[j - 1];
            top_i[j] = top_i[j - 1];
            --j;
        }
        top_p[j] = v;
        top_i[j] = idx;
        if (top_p[top_k - 1] > block_thresh) block_thresh = top_p[top_k - 1];
    };

    // Handle classes 1..3 scalar so the SIMD loop starts at 16-byte aligned c=4!
    int32_t c = 1;
    for (; c < 4 && c < K; ++c) consider(c, row[c]);

#if defined(__aarch64__)
    for (; c + 16 <= K; c += 16) {
        float32x4_t m01 = vmaxq_f32(vld1q_f32(row + c + 0), vld1q_f32(row + c + 4));
        float32x4_t m23 = vmaxq_f32(vld1q_f32(row + c + 8), vld1q_f32(row + c + 12));
        float block_max = vmaxvq_f32(vmaxq_f32(m01, m23));
        if (GAKU_LIKELY(block_max < block_thresh)) continue;
        for (int32_t k = 0; k < 16; ++k) {
            consider(c + k, row[c + k]);
        }
    }
#elif defined(__x86_64__) && defined(__SSE2__)
    __m128 vth = _mm_set1_ps(block_thresh);
    for (; c + 16 <= K; c += 16) {
        __m128 m01 = _mm_max_ps(_mm_loadu_ps(row + c + 0), _mm_loadu_ps(row + c + 4));
        __m128 m23 = _mm_max_ps(_mm_loadu_ps(row + c + 8), _mm_loadu_ps(row + c + 12));
        __m128 m = _mm_max_ps(m01, m23);
        if (GAKU_LIKELY(_mm_movemask_ps(_mm_cmpge_ps(m, vth)) == 0)) continue;
        for (int32_t k = 0; k < 16; ++k) {
            consider(c + k, row[c + k]);
        }
        vth = _mm_set1_ps(block_thresh);
    }
#endif
    for (; c < K; ++c) {
        consider(c, row[c]);
    }

    int32_t count = 0;
    for (int32_t j = 0; j < top_k; ++j) {
        if (top_i[j] <= 0 || top_p[j] < min_prob) continue;
        out_idx[count] = top_i[j];
        out_prob[count] = top_p[j];
        ++count;
    }
    return count;
}

int32_t ctc_argmax_topk(
    const float* GAKU_RESTRICT probs,
    int32_t T,
    int32_t K,
    int32_t top_k,
    float min_cand_prob,
    float step_width,
    CtcDecodedChar* GAKU_RESTRICT out_chars,
    int32_t max_chars) {
    if (!probs || T <= 0 || K <= 1 || !out_chars || max_chars <= 0) return 0;
    if (top_k > kCtcMaxTopK) top_k = kCtcMaxTopK;

    int32_t out_count = 0;
    int32_t prev = 0;
    int32_t span_start = -1;
    int32_t peak_t = -1;
    float   peak_p = 0.0f;
    int32_t span_idx = 0;

    auto flush = [&](int32_t end_t) {
        if (span_start < 0 || out_count >= max_chars) {
            span_start = -1;
            return;
        }
        CtcDecodedChar& ch = out_chars[out_count++];
        ch.class_idx = span_idx;
        ch.prob = peak_p;
        ch.center = (static_cast<float>(span_start + end_t + 1) * 0.5f) * step_width;
        ch.peak_t = peak_t;
        ch.span_start = span_start;
        ch.span_end = end_t;
        ch.num_cands = ctc_row_topk_f32(
            probs + static_cast<size_t>(peak_t) * static_cast<size_t>(K),
            K, top_k, min_cand_prob, ch.cand_idx, ch.cand_prob);
        span_start = -1;
    };

    for (int32_t t = 0; t < T; ++t) {
        int32_t bi = 0;
        float   bp = 0.0f;
        ctc_row_argmax_f32(probs + static_cast<size_t>(t) * static_cast<size_t>(K), K, &bi, &bp);
        if (bi != 0 && bi != prev) {
            flush(t - 1);
            span_start = t;
            peak_t = t;
            peak_p = bp;
            span_idx = bi;
        } else if (bi != 0 && bi == prev) {
            if (bp > peak_p) {
                peak_p = bp;
                peak_t = t;
            }
        } else if (bi == 0) {
            flush(t - 1);
        }
        prev = bi;
    }
    flush(T - 1);
    return out_count;
}

// =================================================================================================
// db_threshold_ccl — Vectorized threshold + Scanline RLE + 8-connected Union-Find CCL + Unclip
// =================================================================================================

namespace {

struct ScanRun {
    int32_t y;
    int32_t x0;     // inclusive
    int32_t x1;     // inclusive
    int32_t parent; // DSU parent index into runs[]
    double  prob_sum;
};

static int32_t dsu_find(std::vector<ScanRun>& runs, int32_t i) {
    while (runs[i].parent != i) {
        runs[i].parent = runs[runs[i].parent].parent;
        i = runs[i].parent;
    }
    return i;
}

static void dsu_union(std::vector<ScanRun>& runs, int32_t a, int32_t b) {
    int32_t ra = dsu_find(runs, a);
    int32_t rb = dsu_find(runs, b);
    if (ra == rb) return;
    if (ra < rb) runs[rb].parent = ra;
    else runs[ra].parent = rb;
}

// Builds a bitmask of pixels > det_thresh for a row (1 bit per pixel packed into uint32_t words).
static void threshold_row_bitmask(
    const float* GAKU_RESTRICT row,
    int32_t nw,
    float det_thresh,
    uint32_t* GAKU_RESTRICT mask_words) {
    const int32_t num_words = (nw + 31) >> 5;
    std::memset(mask_words, 0, static_cast<size_t>(num_words) * sizeof(uint32_t));

    int32_t x = 0;
#if defined(__aarch64__)
    const float32x4_t vth = vdupq_n_f32(det_thresh);
    static const uint32_t kBit0[4] = {1u << 0, 1u << 1, 1u << 2, 1u << 3};
    static const uint32_t kBit1[4] = {1u << 4, 1u << 5, 1u << 6, 1u << 7};
    static const uint32_t kBit2[4] = {1u << 8, 1u << 9, 1u << 10, 1u << 11};
    static const uint32_t kBit3[4] = {1u << 12, 1u << 13, 1u << 14, 1u << 15};
    const uint32x4_t vb0 = vld1q_u32(kBit0);
    const uint32x4_t vb1 = vld1q_u32(kBit1);
    const uint32x4_t vb2 = vld1q_u32(kBit2);
    const uint32x4_t vb3 = vld1q_u32(kBit3);

    for (; x + 16 <= nw; x += 16) {
        GAKU_MCA_BEGIN("db_threshold_mask_neon");
        uint32x4_t m0 = vandq_u32(vcgtq_f32(vld1q_f32(row + x + 0),  vth), vb0);
        uint32x4_t m1 = vandq_u32(vcgtq_f32(vld1q_f32(row + x + 4),  vth), vb1);
        uint32x4_t m2 = vandq_u32(vcgtq_f32(vld1q_f32(row + x + 8),  vth), vb2);
        uint32x4_t m3 = vandq_u32(vcgtq_f32(vld1q_f32(row + x + 12), vth), vb3);
        uint32x4_t mo = vorrq_u32(vorrq_u32(m0, m1), vorrq_u32(m2, m3));
        uint32_t bits16 = vaddvq_u32(mo);
        mask_words[x >> 5] |= (bits16 << (x & 31));
        GAKU_MCA_END("db_threshold_mask_neon");
    }
#elif defined(__x86_64__) && defined(__SSE2__)
    const __m128 vth = _mm_set1_ps(det_thresh);
    for (; x + 16 <= nw; x += 16) {
        GAKU_MCA_BEGIN("db_threshold_mask_sse2");
        uint32_t b0 = static_cast<uint32_t>(_mm_movemask_ps(_mm_cmpgt_ps(_mm_loadu_ps(row + x + 0),  vth)));
        uint32_t b1 = static_cast<uint32_t>(_mm_movemask_ps(_mm_cmpgt_ps(_mm_loadu_ps(row + x + 4),  vth)));
        uint32_t b2 = static_cast<uint32_t>(_mm_movemask_ps(_mm_cmpgt_ps(_mm_loadu_ps(row + x + 8),  vth)));
        uint32_t b3 = static_cast<uint32_t>(_mm_movemask_ps(_mm_cmpgt_ps(_mm_loadu_ps(row + x + 12), vth)));
        uint32_t bits16 = b0 | (b1 << 4) | (b2 << 8) | (b3 << 12);
        mask_words[x >> 5] |= (bits16 << (x & 31));
        GAKU_MCA_END("db_threshold_mask_sse2");
    }
#endif
    for (; x < nw; ++x) {
        if (row[x] > det_thresh) {
            mask_words[x >> 5] |= (1u << (x & 31));
        }
    }
}

}  // namespace

int32_t db_threshold_ccl(
    const float* GAKU_RESTRICT prob,
    int32_t d,
    int32_t nw,
    int32_t nh,
    float det_thresh,
    float box_thresh,
    float unclip_ratio,
    float scale,
    int32_t orig_w,
    int32_t orig_h,
    DbBox* GAKU_RESTRICT out_boxes,
    int32_t max_boxes) {
    if (!prob || !out_boxes || d <= 0 || nw <= 0 || nh <= 0 ||
        orig_w <= 0 || orig_h <= 0 || scale <= 0.0f || max_boxes <= 0) {
        return 0;
    }

    const int32_t num_words = (nw + 31) >> 5;
    std::vector<uint32_t> mask_words(static_cast<size_t>(num_words));
    std::vector<ScanRun> runs;
    runs.reserve(1024);

    int32_t prev_row_begin = 0;
    int32_t prev_row_end = 0;

    for (int32_t y = 0; y < nh; ++y) {
        const float* row = prob + static_cast<size_t>(y) * static_cast<size_t>(d);
        threshold_row_bitmask(row, nw, det_thresh, mask_words.data());

        const int32_t curr_row_begin = static_cast<int32_t>(runs.size());

        // Extract horizontal runs directly from bitmask words using CTZ (skips 32 zero pixels in 1 cycle).
        int32_t w_idx = 0;
        bool in_run = false;
        int32_t run_x0 = 0;
        double run_sum = 0.0;

        for (; w_idx < num_words; ++w_idx) {
            uint32_t w = mask_words[w_idx];
            if (w == 0) {
                if (in_run) {
                    int32_t idx = static_cast<int32_t>(runs.size());
                    runs.push_back({y, run_x0, (w_idx << 5) - 1, idx, run_sum});
                    in_run = false;
                }
                continue;
            }
            const int32_t base_x = w_idx << 5;
            if (w == 0xFFFFFFFFu && base_x + 32 <= nw) {
                if (!in_run) {
                    in_run = true;
                    run_x0 = base_x;
                    run_sum = 0.0;
                }
                for (int32_t k = 0; k < 32; ++k) run_sum += row[base_x + k];
                continue;
            }

            const int32_t lim = std::min(32, nw - base_x);
            for (int32_t b = 0; b < lim; ++b) {
                if ((w >> b) & 1u) {
                    if (!in_run) {
                        in_run = true;
                        run_x0 = base_x + b;
                        run_sum = row[base_x + b];
                    } else {
                        run_sum += row[base_x + b];
                    }
                } else if (in_run) {
                    int32_t idx = static_cast<int32_t>(runs.size());
                    runs.push_back({y, run_x0, base_x + b - 1, idx, run_sum});
                    in_run = false;
                }
            }
        }
        if (in_run) {
            int32_t idx = static_cast<int32_t>(runs.size());
            runs.push_back({y, run_x0, nw - 1, idx, run_sum});
        }

        const int32_t curr_row_end = static_cast<int32_t>(runs.size());

        // Two-pointer 8-connected union between prev row and curr row runs.
        int32_t p = prev_row_begin;
        int32_t c = curr_row_begin;
        while (p < prev_row_end && c < curr_row_end) {
            if (runs[p].x1 < runs[c].x0 - 1) {
                ++p;
            } else if (runs[c].x1 < runs[p].x0 - 1) {
                ++c;
            } else {
                dsu_union(runs, p, c);
                if (runs[p].x1 <= runs[c].x1) ++p;
                else ++c;
            }
        }

        prev_row_begin = curr_row_begin;
        prev_row_end = curr_row_end;
    }

    if (runs.empty()) return 0;

    struct CompStats {
        int32_t min_x;
        int32_t max_x;
        int32_t min_y;
        int32_t max_y;
        int32_t count;
        double  prob_sum;
    };

    const int32_t n_runs = static_cast<int32_t>(runs.size());
    std::vector<int32_t> root_to_comp(static_cast<size_t>(n_runs), -1);
    std::vector<CompStats> comps;
    comps.reserve(128);

    for (int32_t i = 0; i < n_runs; ++i) {
        int32_t r = dsu_find(runs, i);
        int32_t cid = root_to_comp[r];
        const ScanRun& sr = runs[i];
        const int32_t len = sr.x1 - sr.x0 + 1;
        if (cid < 0) {
            cid = static_cast<int32_t>(comps.size());
            root_to_comp[r] = cid;
            comps.push_back({sr.x0, sr.x1, sr.y, sr.y, len, sr.prob_sum});
        } else {
            CompStats& cs = comps[cid];
            if (sr.x0 < cs.min_x) cs.min_x = sr.x0;
            if (sr.x1 > cs.max_x) cs.max_x = sr.x1;
            if (sr.y < cs.min_y)  cs.min_y = sr.y;
            if (sr.y > cs.max_y)  cs.max_y = sr.y;
            cs.count += len;
            cs.prob_sum += sr.prob_sum;
        }
    }

    int32_t out_count = 0;
    for (const CompStats& cs : comps) {
        if (out_count >= max_boxes) break;
        const int32_t bw = cs.max_x - cs.min_x + 1;
        const int32_t bh = cs.max_y - cs.min_y + 1;
        if (cs.count < 4 || std::min(bw, bh) < 3) continue;
        const double mean_score = cs.prob_sum / static_cast<double>(cs.count);
        if (mean_score < static_cast<double>(box_thresh)) continue;

        // Exact PaddleOcr.kt unclip formula:
        const float dist = (static_cast<float>(bw) * static_cast<float>(bh) * unclip_ratio) /
                           (2.0f * static_cast<float>(bw + bh));

        auto clamp_i = [](int32_t v, int32_t lo, int32_t hi) {
            return v < lo ? lo : (v > hi ? hi : v);
        };
        const int32_t l = clamp_i(static_cast<int32_t>(std::lround((cs.min_x - dist) / scale)), 0, orig_w - 1);
        const int32_t t = clamp_i(static_cast<int32_t>(std::lround((cs.min_y - dist) / scale)), 0, orig_h - 1);
        const int32_t r = clamp_i(static_cast<int32_t>(std::lround((cs.max_x + 1 + dist) / scale)), l + 1, orig_w);
        const int32_t b = clamp_i(static_cast<int32_t>(std::lround((cs.max_y + 1 + dist) / scale)), t + 1, orig_h);

        out_boxes[out_count++] = DbBox{l, t, r, b, static_cast<float>(mean_score)};
    }

    return out_count;
}

}  // namespace gaku
