#pragma once

#include <cstdint>

namespace gaku {

constexpr int32_t kCtcMaxTopK = 16;

struct CtcDecodedChar {
    int32_t class_idx = 0;
    float   prob = 0.0f;
    float   center = 0.0f;
    int32_t peak_t = 0;
    int32_t span_start = 0;
    int32_t span_end = 0;
    int32_t num_cands = 0;
    int32_t cand_idx[kCtcMaxTopK]{};
    float   cand_prob[kCtcMaxTopK]{};
};

struct DbBox {
    int32_t left = 0;
    int32_t top = 0;
    int32_t right = 0;
    int32_t bottom = 0;
    float   score = 0.0f;
};

// 4x-unrolled NEON/SIMD argmax over a single row of K floats (breaks loop-carried fmax dep).
// Ties are broken in favor of the smallest index (matching `v > best_val`).
void ctc_row_argmax_f32(const float* row, int32_t K, int32_t* out_idx, float* out_val);

// Thresholded top-k over classes [1..K-1] (skipping blank class 0) using SIMD block reject.
// Returns number of candidates stored (<= top_k), sorted descending by prob (smallest index on tie).
int32_t ctc_row_topk_f32(
    const float* row,
    int32_t K,
    int32_t top_k,
    float min_prob,
    int32_t* out_idx,
    float* out_prob);

// Full CTC greedy collapse + peak-timestep top-k extraction matching PaddleOcr.kt.
// Writes up to max_chars into out_chars and returns the number of decoded characters.
int32_t ctc_argmax_topk(
    const float* probs,
    int32_t T,
    int32_t K,
    int32_t top_k,
    float min_cand_prob,
    float step_width,
    CtcDecodedChar* out_chars,
    int32_t max_chars);

// Vectorized DB probability thresholding + 8-connected scanline run-length union-find CCL +
// box score filtering + PaddleOCR unclip box extraction.
// Returns number of boxes written to out_boxes (<= max_boxes).
int32_t db_threshold_ccl(
    const float* prob,
    int32_t d,
    int32_t nw,
    int32_t nh,
    float det_thresh,
    float box_thresh,
    float unclip_ratio,
    float scale,
    int32_t orig_w,
    int32_t orig_h,
    DbBox* out_boxes,
    int32_t max_boxes);

}  // namespace gaku
