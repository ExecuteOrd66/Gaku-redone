#pragma once

#include <cstdint>

namespace gaku {

// PaddleOCR DB detector normalization constants (applied per [B, G, R] channel):
//   out_c = (val_u8 / 255.0f - mean[c]) / std[c]
//         = val_u8 * scale[c] + bias[c]
// Matches gaku-next PaddleOcr.kt:
//   mean = {0.485f, 0.456f, 0.406f} for (B, G, R)
//   std  = {0.229f, 0.224f, 0.225f} for (B, G, R)
constexpr float kDetScaleB = 1.0f / (255.0f * 0.229f);
constexpr float kDetScaleG = 1.0f / (255.0f * 0.224f);
constexpr float kDetScaleR = 1.0f / (255.0f * 0.225f);
constexpr float kDetBiasB  = -0.485f / 0.229f;
constexpr float kDetBiasG  = -0.456f / 0.224f;
constexpr float kDetBiasR  = -0.406f / 0.225f;

// PaddleOCR SVTR recognizer normalization constants:
//   out_c = val_u8 / 127.5f - 1.0f
constexpr float kRecScale = 1.0f / 127.5f;
constexpr float kRecBias  = -1.0f;

// Fused bilinear resize + RGBA8888 -> BGR + pre-folded (x * scale + bias) FMA directly into
// float32 NHWC buffer [dst_h, dst_w, 3], zero-padding x >= dst_valid_w and y >= dst_valid_h.
// Input bytes per pixel are [R, G, B, A] (Android RGBA_8888 / Bitmap_lockPixels layout).
// Output channels per pixel are [B, G, R].
void det_rgba_to_bgr_norm_nhwc(
    const uint8_t* src_rgba,
    int32_t src_stride_bytes,
    int32_t src_x,
    int32_t src_y,
    int32_t src_w,
    int32_t src_h,
    float* dst_nhwc,
    int32_t dst_w,
    int32_t dst_h,
    int32_t dst_valid_w,
    int32_t dst_valid_h);

// Same as det_rgba_to_bgr_norm_nhwc, writing NCHW [3, dst_h, dst_w] for MindSpore/HiAI.
void det_rgba_to_bgr_norm_nchw(
    const uint8_t* src_rgba,
    int32_t src_stride_bytes,
    int32_t src_x,
    int32_t src_y,
    int32_t src_w,
    int32_t src_h,
    float* dst_nchw,
    int32_t dst_w,
    int32_t dst_h,
    int32_t dst_valid_w,
    int32_t dst_valid_h);

// Fused bilinear resize + RGBA8888 -> BGR + [-1, 1] normalize + zero right-padding directly into
// float32 NHWC buffer [rec_h, rec_w, 3].
void rec_rgba_to_bgr_norm_nhwc(
    const uint8_t* src_rgba,
    int32_t src_stride_bytes,
    int32_t src_x,
    int32_t src_y,
    int32_t src_w,
    int32_t src_h,
    float* dst_nhwc,
    int32_t rec_w,
    int32_t rec_h,
    int32_t dst_valid_w);

// Same as rec_rgba_to_bgr_norm_nhwc, writing NCHW [3, rec_h, rec_w] for MindSpore/HiAI.
void rec_rgba_to_bgr_norm_nchw(
    const uint8_t* src_rgba,
    int32_t src_stride_bytes,
    int32_t src_x,
    int32_t src_y,
    int32_t src_w,
    int32_t src_h,
    float* dst_nchw,
    int32_t rec_w,
    int32_t rec_h,
    int32_t dst_valid_w);

}  // namespace gaku
