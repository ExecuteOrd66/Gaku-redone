## Gaku-redone v3.0.0-alpha4 — Virtual Joycon, Ergonomic Popup & Safe Furigana

### 📱 Obtainium 1-Tap Installation
Users tracking updates via [Obtainium](https://obtainium.imranr.dev/) can add Gaku-redone directly:
```text
obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone
```
Release binaries adhere to standardized naming (`Gaku-v3.0.0-alpha4-{abi}.apk`), allowing Obtainium to automatically match and install the optimal binary for your device's CPU architecture.

---

### ✨ Major Features & Fixes

#### 1. 🕹️ Virtual Transparent Joycon / Thumb Scroll Wheel
- **Ergonomic Thumb Access**: Built-in virtual transparent joycon docked on the thumb-accessible screen edge (user-configurable to Right or Left thumb in Preferences). Ideal for landscape gaming (e.g. Visual Novels on Kirin/Snapdragon phones/tablets).
- **Line Stepping & Haptic Feedback**: Dragging vertically steps through detected text lines (`activeLineIndex`) with tactile clock ticks (`CLOCK_TICK`).
- **Word Cursor Navigation**: Dragging horizontally traverses words on the active line (`activeWordIndex`), highlighting the selected word with a luminous focus box and haptic feedback.
- **Center-Tap Instant Lookup**: Tapping the joycon center triggers an immediate dictionary lookup for the focused word—no need to stretch thumbs across large displays into the screen center.
- **Dedicated Touch Interception**: Joycon touch bounds (`onTouchEvent`) completely isolate interactions, preventing accidental window dragging or resizing during thumb navigation.

#### 2. 🈁 Safe Furigana Positioning & Multi-Line Collision Elimination
- **Strict Bounding Constraints**: Rewrote `clampHorizontalRubyTop` and `clampVerticalRubyLeft` in `RubyAligner`. Furigana is strictly placed **above** kanji (`bottom <= target.top - margin`) for horizontal text and strictly to the **right** (`left >= target.right + margin`) for vertical text. **Furigana never renders overtop of kanji characters.**
- **Active Line Furigana Focus**: In multi-line text captures, furigana is selectively rendered **only on the active line**. This eliminates multi-line ruby collisions and avoids visually overwhelming the player with overlapping text.
- **User-Configurable Furigana Font Size**: Added `furigana_scale_pct` in Preferences (configurable between 30% and 60% of scanned character size, default 50%). Users can adjust furigana size to 1/3, 1/2, or anywhere in between.

#### 3. 📖 10% / 80% / 10% Dictionary Popup Layout
- Overhauled vertical proportions in `WordDetailView.kt` and `Popups.kt` to maximize definition readability:
  - **~10% Sticky Header**: Headword (21sp), inline reading (11.5sp), compact vector pitch curve, audio button, status pill, and close.
  - **~80% Scrollable Definitions**: The vast majority of vertical space is dedicated to scrollable definitions (`layout_weight = 1f`). Deinflections, frequency/Anki metadata, and kanji chips now live inside the scroll container instead of consuming sticky chrome.
  - **~10% Sticky Footer**: Consolidated primary action buttons (Add/Known/Ignore / SRS review grades) into a single compact horizontal bar (30dp).
  - Expanded landscape popup maximum height limit to 86% of display height (and detail binding limit to 72%).

#### 4. 🎨 Experimental Pitch Accent Text Recoloring
- Exposed `experimental_raster_pitch_recolor` in `preferences.xml` under Advanced OCR Settings so users can easily toggle raster glyph recoloring according to NHK pitch accent palettes.

#### 5. ⚡ In-App BSDIFF Delta Patches
- Automated `.patch` files generated against `v3.0.0-alpha3` release APKs for ultra-fast in-app delta updates.

---

### 📦 Asset Checksums
*(Checksums will be updated during release build verification)*
