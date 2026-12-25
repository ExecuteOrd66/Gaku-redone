# Gaku v3.0.0-alpha8: Locked Joycon & Aligned Oklab Pitch Recoloring

## What's New

### 1. Locked-by-Default Floating Joycon & Analog Hold-to-Repeat Steering
- **Locked Stick Default**: Dragging anywhere on the 64dp Joycon bubble now always steers with unlimited thumb travel and never accidentally detaches or drags the bubble across the screen.
- **Spring-Loaded Hold-to-Lift & Momentum Fling**: Hold stationary (`<6dp` slop) for 450ms to unlock Move mode (gold dashed ring, `✥` icon, haptic tick) and drag or fling in the same continuous gesture using raw-screen-coordinate velocity sampling; automatically re-locks and persists on settle or cancel.
- **Analog Hold-to-Repeat & Circular Puck Clamping**: Radially clamps the stick puck inside the outer ring (`14dp`), applies an `8dp` deadzone with dominant-axis hysteresis for both horizontal and vertical text, fires an immediate step, and scales repeat cadence smoothly from `~320ms` near the deadzone down to `~110ms` at full deflection.
- **Move Controls & Position Pinning**: Added a compact **"✥ Move"** chip to the expanded overlay toolbar for explicit one-shot repositioning, plus a **"Pin joycon position"** setting (`joycon_pin_locked`) to disable hold-to-move entirely.
- **Orientation Persistence & Overlay Hygiene**: Stores normalized portrait and landscape positions separately and re-clamps automatically on screen rotation/resize; wires `joycon_edge` preference changes to reset saved coordinates; registers Android Back-gesture exclusion (`systemGestureExclusionRects`, API 29+); automatically hides the Joycon during OCR capture and OwnUI screens; shows a one-time discoverability hint toast; and fixes `L#/#` line-badge overlap with the top arrow and stale badge updates on line step / word tap.

### 2. Pixel-Aligned Raster Pitch-Accent Overlay & Furigana Contrast Sampling
- Fixed the `(-borderInset, -borderInset)` negative x/y offset in `CaptureWindow` by rendering the recolored raster overlay directly into the exact view-local `cropDestRect` computed from float screen-crop origins with bilinear filtering (`ANTI_ALIAS_FLAG | FILTER_BITMAP_FLAG`).
- Fixed the sibling `OklabContrastEngine.analyzeBackground(...)` coordinate mapping so furigana background luminance analysis samples the exact clamped pixel region in `backgroundBitmap`.

### 3. Upgraded `v7` Oklab Raster Pitch Recoloring Engine
- **Oklab Luminance-Preserving Hue Shift**: Replaces harsh binary recoloring/erosion with an `O(1)` startup Oklab LUT (`LUMA_TO_OKL` + hue-aware perceptual lightness clamping and ClearType fringe neutralization), preserving original font anti-aliasing and fine kanji/kana stroke contrast without eroding or inflating stroke width.
- **Line-Style Consensus & Safe Padded Stroke Continuation**: Adds Pass-0 `LineStylePrior` consensus across words on the same line to disambiguate narrow glyphs on white-glow manga lines without overriding dark pills, paired with safe padded boxes and 8-connected core-anchored continuation so stroke tips color cleanly without bleeding onto nearby disconnected furigana.
- **Bright-Sandwich Guard & White-Glow Exterior Moat**: Uses a 1D Bright-Sandwich topological guard to cleanly separate 3-layer white-glow manga text from bold white-on-dark pop lettering, alongside per-component exterior moat flood-fill and inverse-distance 4-edge local background interpolation for gradients and textured paper.
- **Scale-Adaptive Coverage-Space XDoG & Minimal-Alpha `SRC_OVER` De-Haloing**: Combines unblurred continuous weighted-RGB `(2, 4, 3)` linear coverage with `O(N)` sliding-window scale-adaptive `sepBoxR`, an exact minimal-alpha `SRC_OVER` de-haloing solver (with max-alpha overlap guarding), zero-core-saliency border clutter pruning (with rotated-radical protection and optional `16×16` glyph saliency), `floor`/`ceil` tight box bounds, and the `maxL < 160` integer overflow fix.

### 4. Updater & Delta-Patch CI Pipeline Fixes
- **Direct & Chained Delta Patches**: Ships verified BSDIFF40 delta patches from `v3.0.0-alpha7 → v3.0.0-alpha8` (plus direct single-hop baselines from `alpha6` and `alpha5`, ~600 KB vs 60–103 MB full APKs), alongside semver-first version comparison (`26c77fd`).
- **Manifest `versionCode` & Fallback Sync**: Dynamically emits `"versionCode": 2070` in `update-manifest.json` (fixing raw fallback update detection on `v3.0.0-alpha7` devices) and fixes detached-HEAD syncing of `dist/update-manifest.json` back to `main`.
- **Standalone CLI Patcher Bundling**: Properly attaches the Android/Termux PIE `bspatch-aarch64` binary (`tools/bspatch-aarch64`) alongside `bspatch.py` to the GitHub Release, published as `Latest` (`prerelease: false`) for GitHub, Obtainium, and in-app update channels.

---

## Downloads & Verification
All builds are permanently signed with `release.jks` for seamless in-place updates from `v3.0.0-alpha5`–`v3.0.0-alpha7` via the in-app delta updater, Obtainium (`obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone`), or direct APK install. Verify SHA-256 checksums in `SHA256SUMS.txt`.
