// Baseline ("BEFORE") scalar/branchy hot loops with LLVM-MCA markers
// placed directly inside the steady-state inner loop bodies for clean
// apple-to-apple llvm-mca comparison against src/*.cpp.

#include <cstdint>
#include "gaku_native/frame_diff.h"
#include "gaku_native/gdict_format.h"
#include "gaku_native/mca_markers.h"

namespace gaku_before {

// 1. Frame diff deadband-6 tile SAD (1 pixel/iter scalar loop)
GAKU_NOINLINE uint32_t luma_tile_sad_before(
    const uint8_t* GAKU_RESTRICT curr,
    const uint8_t* GAKU_RESTRICT ref,
    int32_t n,
    uint8_t deadband) {
    uint32_t sum = 0;
    #pragma clang loop vectorize(disable) unroll(disable)
    for (int32_t i = 0; i < n; ++i) {
        GAKU_MCA_BEGIN("before_luma_tile_sad_1px");
        int32_t d = static_cast<int32_t>(curr[i]) - static_cast<int32_t>(ref[i]);
        int32_t ad = d < 0 ? -d : d;
        int32_t db = ad > deadband ? (ad - deadband) : 0;
        sum += static_cast<uint32_t>(db);
        GAKU_MCA_END("before_luma_tile_sad_1px");
    }
    return sum;
}

// 2. OCR det 1:1 RGBA -> BGR normalize (1 pixel/iter scalar with unfused div/sub)
GAKU_NOINLINE void ocr_preproc_1to1_before(
    const uint8_t* GAKU_RESTRICT src,
    float* GAKU_RESTRICT dst,
    int32_t width) {
    #pragma clang loop vectorize(disable) unroll(disable)
    for (int32_t x = 0; x < width; ++x) {
        GAKU_MCA_BEGIN("before_ocr_preproc_1to1_1px");
        const uint8_t* p = src + x * 4;
        float* d = dst + x * 3;
        d[0] = (static_cast<float>(p[2]) / 255.0f - 0.485f) / 0.229f;
        d[1] = (static_cast<float>(p[1]) / 255.0f - 0.456f) / 0.224f;
        d[2] = (static_cast<float>(p[0]) / 255.0f - 0.406f) / 0.225f;
        GAKU_MCA_END("before_ocr_preproc_1to1_1px");
    }
}

// 3. CTC argmax over K classes (1 float/iter scalar loop-carried fmax dependency)
GAKU_NOINLINE void ctc_argmax_before(
    const float* GAKU_RESTRICT row,
    int32_t K,
    int32_t* out_idx,
    float* out_val) {
    int32_t bi = 0;
    float bp = row[0];
    #pragma clang loop vectorize(disable) unroll(disable)
    for (int32_t c = 1; c < K; ++c) {
        GAKU_MCA_BEGIN("before_ctc_argmax_1f");
        float v = row[c];
        if (v > bp) {
            bp = v;
            bi = c;
        }
        GAKU_MCA_END("before_ctc_argmax_1f");
    }
    *out_idx = bi;
    *out_val = bp;
}

// 4. DB probability threshold bitmask (1 pixel/iter scalar)
GAKU_NOINLINE void db_threshold_before(
    const float* GAKU_RESTRICT row,
    int32_t nw,
    float thresh,
    uint32_t* GAKU_RESTRICT mask_words) {
    #pragma clang loop vectorize(disable) unroll(disable)
    for (int32_t x = 0; x < nw; ++x) {
        GAKU_MCA_BEGIN("before_db_threshold_1px");
        if (row[x] > thresh) {
            mask_words[x >> 5] |= (1u << (x & 31));
        }
        GAKU_MCA_END("before_db_threshold_1px");
    }
}

// 5. GDict binary search (classic branchy lo/hi search)
GAKU_NOINLINE int32_t gdict_bsearch_before(
    const gaku::gdict::KanjiIndexEntry* GAKU_RESTRICT entries,
    uint32_t count,
    uint32_t cp) {
    int32_t lo = 0;
    int32_t hi = static_cast<int32_t>(count) - 1;
    while (lo <= hi) {
        GAKU_MCA_BEGIN("before_gdict_bsearch_step");
        int32_t mid = lo + ((hi - lo) >> 1);
        uint32_t v = entries[mid].codepoint;
        if (v == cp) return mid;
        if (v < cp) lo = mid + 1;
        else hi = mid - 1;
        GAKU_MCA_END("before_gdict_bsearch_step");
    }
    return -1;
}

}  // namespace gaku_before
