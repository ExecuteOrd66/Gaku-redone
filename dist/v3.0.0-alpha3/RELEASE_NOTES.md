## Gaku-redone v3.0.0-alpha3 — UX & Architecture Overhaul

### 📱 Obtainium 1-Tap Installation
Users tracking updates via [Obtainium](https://obtainium.imranr.dev/) can add Gaku-redone directly:
```text
obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone
```
Release binaries adhere to standardized naming (`Gaku-v3.0.0-alpha3-{abi}.apk`), allowing Obtainium to automatically match and install the optimal binary for your device's CPU architecture.

---

### ✨ Major Features & UX Improvements

#### 1. Redesigned Overlay & Persistent Quick Toolbar
- **Compact Floating Pill**: Replaced the bulky, obstructive persistent bar with a miniature top-right pill displaying small Audio (`🔊`) and AI (`✦`) buttons.
- **Dynamic Control Expansion**: Full controls (`● Auto`, `❄ Freeze`, `Comprehension`, `🔊 Speak`, `✦ Explain`, `≡ Log`) expand cleanly only during long-press/hold, box drag, or when pulled into floating mode.
- **Sleek Micro Handles**: Corner circles reduced from 14dp down to 3.5dp dots (preserving an invisible 22dp touch reach for effortless resizing).
- **Persistent Scan Frame**: The purple scan crop frame stays visible throughout active OCR scans (`setBusy`), while skipping inner fill during capture to prevent screenshot pollution.
- **Responsive 230ms Tap-and-Hold**: Reduced long-press duration from 500ms down to 230ms for snappier interaction.
- **Magnetic Text Edge Snap Grid**: Replaced screen center-snapping with magnetic snapping to OCR text boxes and lines detected from the previous scan with 7dp padding.

#### 2. Furigana Collision Prevention & Pitch Accent Palette
- **Multi-Line Collision Prevention**: `RubyAligner` now enforces vertical line clearance boundaries—ruby badges on non-active lines are suppressed whenever line spacing would encroach on the text above.
- **Pitch Accent Color Coding**: Badges and ruby text reflect standard NHK/Wadoku colors:
  - **Atamadaka (頭高)**: Red (`#ef4444`)
  - **Nakadaka (中高)**: Orange (`#f97316`)
  - **Odaka (尾高)**: Green (`#22c55e`)
  - **Heiban (平板)**: Blue (`#3b82f6`)
- **Experimental Raster Text Recoloring**: New experimental setting that recolors raster text with a 0.85f glyph erosion shrink, creating an outline preserving background contrast without inflating font weight.
- **Offline TTS Audio**: Fixed audio routing to `USAGE_MEDIA` and restored auto-OCR fallback on the persistent toolbar.

#### 3. Overhauled Dictionary Popup Card
- **Miniature Pitch Accent Indicator**: Relocated the pitch accent curve from taking an entire row into a miniature vector downstep graph in the top header line directly to the left of the `[🔊]` audio button.
- **Dynamic Popup Scaling**: Added `popup_scale_pct` in Preferences (70% to 130%) to adapt to any display density.
- **Tightened Spacing**: Reduced outer padding to 12dp horizontal / 8dp vertical and compacted row spacing.
- **Recursive Lookups in Definitions**: Tapping any word or kanji in definitions or example sentences pushes a new lookup onto the breadcrumb stack with smooth `‹` back navigation.
- **Kanji Etymology & 214 Kangxi Radicals**: Directly displays classical radical name (`部首: 氵 · Water`), classification (`六書: 形声`), stroke count (`7画`), and animated KanjiVG stroke order toggle.

#### 4. Sentence History, Dictionaries & Storage
- **Auto-Rescan Overlap Suppression**: Silently suppresses auto-rescan whenever sentence history, popups, or native overlay elements overlap the scan crop, eliminating rescan loops that closed open sentences.
- **Full-Screen Screenshot Capture**: Captures the entire screen in low-quality AVIF or WebP with user-configurable quality (5%–90%, default 30%) for history and Gemini AI.
- **Configurable Screenshot Retention**: Added `screenshot_retention_days` (default: 7 days / 1 week; options: 1, 3, 7, 14, 30 days, or Forever). Automatically prunes expired screenshot blobs in `UserDb` on startup and history view, preserving mined sentences and vocabulary metadata.
- **Cleaned Built-in Dictionaries Section**: Removed obsolete Sudachi download/install buttons since Sudachi.rs (GSD1) is now built in (16.2 MB zero-copy).
- **Takaboto-Style English-to-Japanese Reverse Search**: Instant English queries in `LookupActivity` and `Dictionary.kt` with headword matching and frequency rank sorting.

#### 5. In-App BSDIFF Mobile Delta Updates
- Streaming on-device `bspatch` engine reconstructing the target APK directly from `/data/app/.../base.apk` + `.patch` (saving ~95% bandwidth).
- Release utility in `tools/make_delta_patch.py`.

---

### 📦 Asset Checksums (SHA-256)
```text
515080d5a2b1712abe0ac6ba4c8505a06c6a237ddb45ef8d145eed4ce1eda992  Gaku-v3.0.0-alpha3-arm64-v8a.apk
f1a6f16817e97f24f2363ebd9f91aa457dc817257ae182e4c3260d9b343c4348  Gaku-v3.0.0-alpha3-universal.apk
2edfe2021a00f927d1489523846e82dd284f4d93ddfad3ea9deb8ef13b915ae4  Gaku-v3.0.0-alpha3-huawei-arm64-v8a.apk
21a8a95c6482688eb9f1d2abc55f82d456f5a9940826fcde70e7511a7f5d171e  Gaku-v3.0.0-alpha3-armeabi-v7a.apk
14fa9850109183f092474da6c10388f6f9cb45f68f28cc4d4f3ea8c6e9ddccce  Gaku-v3.0.0-alpha3-x86_64.apk
```
