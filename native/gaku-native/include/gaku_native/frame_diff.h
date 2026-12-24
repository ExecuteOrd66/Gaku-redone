#pragma once

#include <cstdint>

namespace gaku {

constexpr int32_t kLumaW = 64;
constexpr int32_t kLumaH = 32;
constexpr int32_t kLumaPixels = kLumaW * kLumaH;  // 2048 bytes (L1-resident)

constexpr int32_t kTileCols = 8;
constexpr int32_t kTileRows = 4;
constexpr int32_t kNumTiles = kTileCols * kTileRows;  // 32 tiles of 8x8 pixels
constexpr int32_t kTilePixels = 64;

constexpr uint8_t kDefaultDeadband = 6;

enum class RescanState : int32_t {
    PAUSED = 0,
    IDLE = 1,
    CHANGING = 2,
    STABILIZING = 3,
    TRIGGER_OCR = 4,
    COOLDOWN = 5,
};

struct RescanConfig {
    uint32_t static_ms = 100;             // Configurable 50..500 ms (default 100 ms)
    uint32_t cooldown_ms = 150;           // Post-OCR cooldown (default 150 ms)
    uint8_t  deadband = kDefaultDeadband; // Per-pixel noise floor (default 6)
    float    tile_static_thresh = 6.0f;   // Per-tile mean deadband SAD <= 6 -> static
    float    tile_change_thresh = 18.0f;  // Max non-osc tile mean SAD > 18 -> changing
    float    global_change_thresh = 2.5f; // Global mean deadband SAD > 2.5 -> changing
    uint32_t min_changed_tiles = 2;       // >= 2 non-osc tiles above static thresh -> changing
    uint32_t osc_ttl_frames = 90;         // Frames before an inactive oscillating tile expires
};

struct RescanDecision {
    RescanState state = RescanState::IDLE;
    bool        should_trigger_ocr = false;
    uint32_t    recommended_poll_ms = 40; // 40ms (~25Hz) in IDLE/COOLDOWN, 16ms (60Hz) in CHANGING/STABILIZING
    uint32_t    non_osc_changed_tiles = 0;
    uint32_t    osc_mask = 0;
    float       max_non_osc_tile_mean = 0.0f;
    float       global_mean_sad = 0.0f;
    int64_t     stable_elapsed_ms = 0;
};

struct TileSadSummary {
    uint32_t total_sad = 0;
    uint32_t non_osc_total_sad = 0;
    uint32_t non_osc_changed_tiles = 0;
    uint32_t all_changed_tiles = 0;
    uint32_t changed_mask = 0;
    uint16_t max_non_osc_tile_sad = 0;
    uint16_t max_all_tile_sad = 0;
};

// Zero-copy strided RGBA8888 -> 64x32 BT.601 luma (2048 B L1-resident).
// If ref_luma != nullptr and out_tile_sad != nullptr, computes fused deadband per-pixel abs-diff
// and 8x4 (32-tile) SAD accumulation in the same pass, returning total deadband SAD.
uint32_t roi_rgba_to_luma_tile_sad(
    const uint8_t* rgba,
    int32_t row_stride,
    int32_t pixel_stride,
    int32_t img_w,
    int32_t img_h,
    int32_t roi_x,
    int32_t roi_y,
    int32_t roi_w,
    int32_t roi_h,
    uint8_t* out_luma,
    const uint8_t* ref_luma = nullptr,
    uint16_t* out_tile_sad = nullptr,
    uint8_t deadband = kDefaultDeadband);

// Vectorized deadband-6 per-pixel abs-diff + 8x4 (32-tile) SAD between two 64x32 luma buffers.
// Returns total deadband SAD across all 2048 pixels.
uint32_t luma_tile_sad(
    const uint8_t* curr_luma,
    const uint8_t* ref_luma,
    uint16_t* out_tile_sad,
    uint8_t deadband = kDefaultDeadband);

// Summarizes a 32-tile SAD array against static threshold & oscillation bitmask.
TileSadSummary summarize_tile_sads(
    const uint16_t tile_sad[kNumTiles],
    uint32_t osc_mask,
    uint16_t static_tile_sad_thresh);

class AutoRescanStateMachine {
public:
    explicit AutoRescanStateMachine(const RescanConfig& cfg = {});

    void configure(const RescanConfig& cfg);
    const RescanConfig& config() const { return cfg_; }
    RescanState state() const { return state_; }
    uint32_t osc_mask() const { return osc_mask_; }
    bool has_baseline() const { return has_baseline_; }

    // Pause/resume diffing (e.g., overlay hidden, dragging, popup open, own UI visible).
    void set_paused(bool paused);

    // Captures post-render baseline (prevents AUTO_MIRROR underline self-triggering).
    void update_baseline(const uint8_t luma[kLumaPixels], int64_t timestamp_ns);
    void update_baseline_from_rgba(
        const uint8_t* rgba, int32_t row_stride, int32_t pixel_stride,
        int32_t img_w, int32_t img_h,
        int32_t roi_x, int32_t roi_y, int32_t roi_w, int32_t roi_h,
        int64_t timestamp_ns);

    // Called by pipeline after OCR finishes (or cancels) to enter COOLDOWN.
    void notify_ocr_complete(int64_t timestamp_ns);

    // Resets history and returns to IDLE (or PAUSED if paused).
    void reset();

    // Advances the state machine with a 64x32 luma frame at monotonic timestamp_ns.
    RescanDecision process_luma(const uint8_t luma[kLumaPixels], int64_t timestamp_ns);

    // Zero-copy convenience entry point directly from ImageReader RGBA8888 plane.
    RescanDecision process_rgba(
        const uint8_t* rgba, int32_t row_stride, int32_t pixel_stride,
        int32_t img_w, int32_t img_h,
        int32_t roi_x, int32_t roi_y, int32_t roi_w, int32_t roi_h,
        int64_t timestamp_ns);

private:
    bool is_changed_from_summary(const TileSadSummary& s) const;
    void update_oscillation_detector(const uint8_t curr[kLumaPixels],
                                     const uint16_t vs_prev_tile_sad[kNumTiles],
                                     uint16_t static_raw_thresh);
    void push_history(const uint8_t curr[kLumaPixels]);

    RescanConfig cfg_;
    RescanState  state_ = RescanState::IDLE;

    alignas(16) uint8_t baseline_luma_[kLumaPixels]{};
    alignas(16) uint8_t prev_luma_[kLumaPixels]{};
    alignas(16) uint8_t prev2_luma_[kLumaPixels]{};
    alignas(16) uint8_t stable_anchor_[kLumaPixels]{};
    alignas(16) uint8_t scratch_luma_[kLumaPixels]{};

    bool has_baseline_ = false;
    bool has_prev_ = false;
    bool has_prev2_ = false;

    int64_t stable_since_ns_ = 0;
    int64_t cooldown_until_ns_ = 0;

    uint32_t osc_mask_ = 0;
    uint16_t osc_ttl_[kNumTiles]{};
    uint8_t  osc_hits_[kNumTiles]{};
};

}  // namespace gaku
