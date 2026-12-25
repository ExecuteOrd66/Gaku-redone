# Gaku v3.0.0-alpha9: Furigana Contrast, Fast Scan, Joycon & Masked Pitch Clear

## What's New

### 1. Furigana Contrast & Pill Geometry Fix (with Pitch Recolouring)
- **Non-Collapsing Multi-Line Pills**: Fixed `RubyAligner.clampHorizontalRubyTop` and `clampVerticalRubyLeft` so ruby backing pills never collapse to ~3 px on tightly spaced multi-line text, and added canvas-edge guards so pills never clip off-canvas.
- **Adaptive Compact Sizing**: Added `RubyAligner.resolveCompactTextSize` to modestly scale down furigana only when the compacted pill fits cleanly inside the gap; otherwise keeps full-size readable text and a full-height backing pill.
- **Pitch-Recoloured Background Compositing**: `CaptureWindow.analyzeFuriBackground` now composites `rasterRecolorBitmap` via `SRC_OVER` over `backgroundBitmap` and boosts effective complexity (`σ >= 0.18`) whenever a pill overlaps recoloured strokes or adjacent lines.
- **Alpha-Aware Oklab Contrast & Zero-Alloc Caching**: Added a 256-entry `SRGB_TO_LINEAR` LUT, adaptive pill opacity (`calculateEffectivePillOpacity`), and true composited contrast enforcement (`ΔL >= 0.65`) in `OklabContrastEngine`, plus cached `CompositeAnalysis` / `PillStyle` / line bounds in `CaptureWindow` to eliminate per-frame `getPixels()` and heap allocations during `onDraw()`. Added `updateWordsInPlace(words)` so background dictionary enrichment never resets cursor selection or wipes caches.

### 2. Faster End-to-End OCR Scan Pipeline
- **Eliminated ~760 ms Static-Screen Stall**: Syncs `ReaderController.runOcr()` on a 1-shot `OnDrawListener` / API 29+ frame commit callback before hiding overlays, and calls `ScreenCapturer.captureRoi(..., timeoutMs = 140L)`.
- **Zero-Copy ROI Extraction**: Added `CapturedFrame` and `ScreenCapturer.captureRoi(...)` to extract tight crop bounds directly from `ImageReader`'s `ByteBuffer` without allocating a full-screen bitmap unless explicitly requested, plus single-bitmap padded-stride `toBitmap()`.
- **Off-Main-Thread & Parallel Processing**: Moves full-screenshot compression to run in parallel with OCR (with thread-safe `RefBitmap` reference counting), moves crop JPEG/history/immersion persistence off the critical path, runs `render()` and `RasterPitchRecolorEngine` on `Dispatchers.Default`, defers `enrichImported` until after initial overlay paint, and only hides `toolbar`/`joycon` when they intersect the crop or when capturing a full screenshot.
- **Faster Recognition, Dictionary & Recolouring**: Added an 8,000-entry `Dictionary.pitchCache` LRU, reused the cached detector RGBA direct buffer for horizontal line recognition in `NativeOcrOps` / `PaddleOcr` (eliminating per-line crop bitmaps), reused a direct output `ByteBuffer` + `FloatArray` in `LiteRtBackend`, and tightened `RasterPitchRecolorEngine` `getPixels` / `setPixels` to the minimal union bounding box with 0.0 px coordinate alignment.

### 3. Joycon Double-Click & Long-Hold Rescan / Visibility Fixes
- **Interaction Lifecycle Pausing**: Added `RescanPauseReason.JOYCON_ACTIVE` and deduplicated `onInteractionChanged` lifecycle callbacks across touch, steering, hold-to-move, drag, fling, settle, and hide so holding or dragging never triggers false rescans or brief disappearance.
- **Joycon-First Hit Routing & Clean Toggle**: Updated `Scrim` / `ScrimHitRouter` to check `JoyconBubble` before `CaptureWindow` or outside taps, toggled the open popup cleanly on second tap (`isSamePopupWord`), guarded auto-rescans while `joycon.isInteracting`, and refreshed post-render baselines after stepping, popup close, and inline edits.

### 4. Immediate Masked Stale Pitch-Colour Clearing
- **Scoped Double-Buffered Pixel Monitoring**: Added zero-allocation `MaskedPitchChangeDetector` monitoring only pixels affected by `rasterRecolorBitmap` (`alpha` 1..244 plus the 1 px 4-adjacent contour around opaque `alpha > 244` strokes, uniformly strided up to 2,048 pixels) directly on `ImageReader`'s `ByteBuffer`.
- **Instant Clear, Animation-Immune**: Compares both frame-to-frame (`prevRgb`) and post-render baseline (`baseRgb`) to clear stale pitch colours immediately regardless of Auto-Rescan settle time or enabled state while ignoring unrelated animated backgrounds elsewhere in the crop. Safely stays silent during Freeze, Popup, Joycon interaction, Drag, and OCR, and re-arms via `rearmPendingBaseline()` if a clear is preempted.

### 5. Separated Sentence vs. Word TTS
- Top Speak buttons (`OverlayToolbar` `🔊` and `LookupActivity` `🔊 Speak`) speak the full sentence.
- Word popup `WordDetailView` `🔊` speaks the specific word only (`speakSentence = false`; removed the long-press sentence trigger and `🔊 Sent.` footer chip), and both `ReaderController.onSpeak` and `LookupActivity.onSpeak` honor `speakSentence` via `resolveWordSpeakText`.

### 6. Updater Integrity & Invariant Delta Patch Tooling
- **Base APK Verification & Fallback (`7e265d8`)**: Enforces base APK SHA-256 verification before applying delta patches, with automatic fallback to full-APK download on error.
- **Build-Invariant Custom Patch Workflow (`c0265e1`)**: Adds build-invariant BSDIFF40 custom patch generator and GitHub Actions workflow.

---

## Downloads & Verification
All builds are permanently signed with `release.jks` for seamless in-place updates from `v3.0.0-alpha6`–`v3.0.0-alpha8` via the in-app delta updater, Obtainium (`obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone`), or direct APK install. Verify SHA-256 checksums in `SHA256SUMS.txt`.
