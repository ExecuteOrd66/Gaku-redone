## Gaku-redone v3.0.0-alpha6 — Pure Raster Pitch Recoloring, Floating Momentum Joycon, Oklab Furigana Engine & Sentence-Chunk TTS

> [!TIP]
> **Seamless In-Place Update**: `v3.0.0-alpha6` is signed with the permanent release keystore established in `v3.0.0-alpha5`. Upgrading from `v3.0.0-alpha5` via in-app delta patch, direct APK install, or Obtainium works seamlessly in-place without uninstalling.

---

### 📱 Obtainium 1-Tap Installation
Users tracking updates via [Obtainium](https://obtainium.imranr.dev/) can add Gaku-redone directly:
```text
obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone
```
Standardized APK naming (`Gaku-v3.0.0-alpha6-{abi}.apk`) ensures Obtainium matches the exact architecture for your device.

---

### ✨ What's New in Alpha 6

#### 1. 🎨 Pure Raster Image Pitch Accent Recoloring (100% Font Match)
- **Zero Android System Font Overlays**: Completely replaces the previous `canvas.drawText` overlay. Characters are no longer drawn on top with Android fonts.
- **Direct Raster Pixel Modulation**: Operates directly on the raw bitmap pixels captured from the screen, preserving the game or visual novel's original typography, pixel art, and rendering style.
- **Morphological Erosion (Glyph Shrink)**: Applies 4-connected (and 8-connected diagonal) erosion to shrink the recolored interior by 1–2 pixels, keeping the outer perimeter transparent so the original raster edges form a natural, sharp outline without stroke thickness inflation.
- **Ultra-Fast Performance**: Zero heap allocations in the inner loop via auto-growing thread-local primitive scratch buffers and integer ITU-R BT.601 luminance math (`(r*77 + g*151 + b*28) ushr 8`).

#### 2. 🕹️ Floating Joycon Bubble with Momentum Fling Physics
- **Independent Floating Overlay**: Moved out of the scan window into an autonomous floating bubble (`Overlay.params(bubbleSize, bubbleSize)`) that can be parked anywhere on screen.
- **Momentum Physics & Edge Bounce**: Equipped with fling velocity tracking, smooth exponential friction decay (`0.15^dt`), and elastic screen boundary bouncing (`-0.45 * v`).
- **Tactile Word Navigation**: Center-tap instant lookup, multi-line indicator badge (`L1/3`), and directional stepping with haptic tick feedback.
- **Persistent Coordinates**: Automatically remembers bubble position across sessions (`joyconX`, `joyconY`).

#### 3. 👁️ Oklab Adaptive High-Contrast Furigana Engine
- **Exact Perceptual Oklab Math**: Built on the Björn Ottosson (2020) Oklab color space with IEC 61966-2-1 sRGB transfers and binary-search gamut mapping.
- **Local Background & Complexity Analysis**: Computes mean lightness and standard deviation ($\sigma$) around furigana badges to measure background texture noise (anime hair, fountain spray, text-on-text).
- **Dynamic Scrim Opacity**: Scales pill opacity from 0.82 on flat backgrounds up to 0.98 on noisy backgrounds to eliminate bleed-through.
- **APCA / WCAG Accessibility ($\Delta L \ge 0.65$)**: Enforces minimum perceptual contrast for small text.
- **Dark Mode Pitch Lightness Boosting**: Boosts Heiban blue from $L \approx 0.50$ to $L \ge 0.85$ (vivid sky blue/cyan), and Atamadaka red, Nakadaka orange, and Odaka green to vibrant, readable tones ($L \ge 0.80$).
- **Contrasting Borders & Text Halos**: Adds crisp contrasting pill borders and text shadow halos on high-complexity backgrounds.
- **Safe Multi-Line Clearance**: Fixed `clampHorizontalRubyTop` so ruby bounds are strictly non-inverted and ruby text never paints over adjacent kanji lines.

#### 4. 🔊 Sentence-Chunk TTS Context (Scanned Overlay & In-App Lookup)
- **Natural Sentence Flow**: Both the persistent quick toolbar "🔊 Speak" button and popup audio tap now provide the entire clean sentence chunk (`parsed.text` with line-breaks stripped) to the TTS model instead of fragmented word-by-word queries.
- **In-App Lookup Screen**: Fixed "🔊 Speak" in `LookupActivity` to deliver the complete parsed sentence chunk containing the focused word (or the entire input text) rather than just the isolated word reading.

#### 5. 📖 Pure-Kana Pitch Accent Resolution & Pitch-Colored Lookups
- **Kana Word Pitch Fallback**: `Dictionary.pitch()` and `CardData.complete()` now fall back to expression surface when `reading` is empty for pure-kana terms (e.g. `いいえ`, `わかった`), resolving pitch accents and audio graphs cleanly.
- **Pitch-Colored Tokens & Headwords**: Tokens in `LookupActivity` and headwords in `WordDetailView` are styled with pitch accent category colors across light and dark themes.
