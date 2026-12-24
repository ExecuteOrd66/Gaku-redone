# Gaku-redone (`v3.0.0-alpha1`)

**Gaku-redone** is a ground-up, zero-GMS Japanese on-screen OCR reader, zero-copy dictionary engine, and immersion SRS mining suite for Android (API 28–36) — combining the best architecture of **`gaku-next`** (clean 10-module Kotlin + Rust/C++ JNI, Sumi Ink & Washi Paper Material 3 UI, FSRS-7/6 offline SRS, Jiten/JPDB/AnkiDroid/AnkiConnect) and **`Gaku`** (Sumi `PresetBar` with Instant toggle, dashboard quick-lookup, interactive tutorial), upgraded with **LiteRT 2.5.0 + Huawei Kirin 3-Tier NPU/GPU/CPU acceleration**, **unified `GDK2` `.gdict` dictionary compression**, **100 ms native NEON Auto-Rescan**, **Auto-TTS (Local / Gemini / Google Cloud)**, **Google Helium (`gemini-helium`) sentence nuance explanations**, and **Migaku-beating immersion tools**.

> **100% Zero-GMS Verified**: `dexdump` confirms **0 `com.google.android.gms.*` classes** in both `standard` and `huawei` APKs — runs identically on standard Android, Huawei HarmonyOS / EMUI, GrapheneOS, LineageOS, and microG.

---

## Download — Device-Targeted APKs (`v3.0.0-alpha1`)

All release APKs are signed, 16 KB page-aligned (`zipalign -P 16` + `0x4000` ELF LOAD segments), and bundle zero-copy `mmap` **`gaku.gdict`** (**0 MB extracted disk**, cutting total on-device storage by **61.5%** vs `gaku-next`'s ~165 MB footprint).

Download from the **[v3.0.0-alpha1 GitHub Release](https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v3.0.0-alpha1)** (see [`dist/APK_GUIDE.md`](dist/APK_GUIDE.md) and [`dist/SHA256SUMS.txt`](dist/SHA256SUMS.txt)):

| APK | Package ID | Size | On-Device Footprint (vs `gaku-next` ~165 MB) | Best For |
|---|---|---:|---:|---|
| **[`gaku-redone-standard-arm64-v8a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha1/gaku-redone-standard-arm64-v8a.apk)** *(Recommended)* | `app.gaku.reader` | **60.60 MiB** (63.54 MB) | **63.5 MB (-61.5%)** | Modern 64-bit ARM phones & tablets (Snapdragon, Dimensity, Exynos, Tensor, and Kirin via LiteRT 2.5) |
| **[`gaku-redone-huawei-kirin-arm64-v8a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha1/gaku-redone-huawei-kirin-arm64-v8a.apk)** | `app.gaku.reader.huawei` | **98.43 MiB** (103.21 MB) | **103.2 MB (-37.4%)** | Huawei / Honor Kirin 980–9030 devices (adds Tier 1 HiAI DaVinci NPU MindSpore `.ms` + LiteRT 2.5 fallback) |
| **[`gaku-redone-standard-armeabi-v7a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha1/gaku-redone-standard-armeabi-v7a.apk)** | `app.gaku.reader` | **56.00 MiB** (58.72 MB) | **58.7 MB (-64.4%)** | Older 32-bit ARM Android 9+ devices |
| **[`gaku-redone-standard-x86_64.apk`](https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha1/gaku-redone-standard-x86_64.apk)** | `app.gaku.reader` | **64.10 MiB** (67.21 MB) | **67.2 MB (-59.3%)** | x86_64 tablets, Chromebooks (ARC++/ARCVM), Android Emulators |
| **[`gaku-redone-standard-universal.apk`](https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha1/gaku-redone-standard-universal.apk)** | `app.gaku.reader` | **88.59 MiB** (92.89 MB) | **92.9 MB (-43.7%)** | Universal all-ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`) |

---

## Key Highlights & Architecture

### 1. LiteRT 2.5.0 + Huawei Kirin 3-Tier OCR & Model Tiers (`:core:ocr`, `:core:ocr-litert`, `:core:ocr-mindspore`)
- **Pure LiteRT `2.5.0` `CompiledModel` API**: Process-wide `Environment`, zero-copy `mmap` model loading, preallocated `TensorBuffer`s, XNNPACK-FP16 (`xnnPackFlags = 0x23`), and ML Drift GPU (`FP16_WITH_FP32_ACCUM`, `infiniteFloatCapping = true`).
- **Huawei Kirin 3-Tier State Machine (`DeviceCapabilityProbe` + `KirinBackendSelector`)**:
  1. **Tier 1 (`huawei` flavor)**: Kirin DaVinci NPU via MindSpore Lite + HiAI (Kirin 980/990/9000/9000S/9010/9020/9030).
  2. **Tier 2**: LiteRT 2.5.0 ML Drift GPU (Mali / Maleoon guarded with `NumericalSanityGuard`, shader-cache disabled by default on Maleoon, SwiftShader/llvmpipe auto-rejected, persistent `GpuDecisionCache`).
  3. **Tier 3**: LiteRT 2.5.0 XNNPACK-FP16 guaranteed floor with Taishan 2-way SMT deduplication (`physicalBigCores` cap: 2–4T, never oversubscribed to 12 threads).
- **4-Tier PP-OCRv6 Model Registry (`OcrModelTierManager`)**:
  - Ships `balanced_fp16` bundled (`ppocrv6_small_det_736_fp16.tflite` 4.78 MiB + JP-pruned 7,732-char `ppocrv6_small_rec_640_jp_fp16.tflite` 7.61 MiB = **12.41 MiB**, **-36.9%** smaller than `gaku-next`'s 20.6 MB models at **+0.00 pp ΔCER**).
  - Supports SHA-256 verified atomic tier switching (`ultra_lite` 5.32 MB, `compact_w8` 7.12 MB, `balanced_fp16` 13.03 MB [bundled], `high_accuracy` 15.74 MB) + 1-tap reset.
- **Upgraded Vertical Reflow & Furigana Stripping**: Adaptive Otsu + Sobel-Y valley projection with confidence-gated 90° CCW fallback, furigana stripping, dictionary-guided kanji auto-correction (`OcrCorrector`), and top-k lookalike candidate repair.

### 2. Unified `GDK2` (`.gdict`) Zero-Copy Dictionary Engine (`native/gaku-native/`, `:core:dictionary`)
- Replaces the legacy `60.21 MiB` (`63,139,840 B`) SQLite `gaku_dict.db` with a custom OpenZL-inspired **`GDK2`** binary container (`assets/dict/gaku.gdict`, Stored uncompressed in the APK for direct `AssetManager.openFd()` `mmap`):
  - **Size**: **`12.13 MiB` (`12,724,312 B`)** — **4.96× smaller** than SQLite + **0 bytes extracted on device** (**~76 MB saved** immediately on first launch).
  - **Coverage**: All **219,375 JMdict entries** (500,625 forms, 254,954 senses, 12,855 reading restrictions), **124,137 Kanjium pitch accents**, and **13,108 KANJIDIC2 kanji** (incl. 303 non-BMP kanji) — verified **100.00% exact parity** against SQLite.
  - **Format**: Order-preserving `JP-Lex` (`JPK1`) Japanese encoding (1 B kana = 3× smaller, 2 B CJK = 1.5× smaller), O(1) 8-byte `EntryMeta2` hot metadata (**4.8 ns/query** — zero Zstd decode during DP sentence parsing), Dual-Stream Columnar 16 KB Zstd-19 frames with separate trained JP/EN dictionaries, and **0.86 µs** exact key lookups.
- **On-Device Yomitan `.zip` → `.gdict` Compiler (`ImportedDictionaries`)**: Compiles imported bilingual, monolingual, and `term_meta` frequency/pitch Yomitan archives on device into compact `GDK2-YOMITAN` Binary AST `.gdict` files (`filesDir/dicts/<id>.gdict`) with instant `File.delete()` removal (zero SQLite `VACUUM`).
- **Tokenization & Kanji**: On-demand SHA-256-verified SudachiDict + Rust `sudachi.rs` JNI (`libgaku_sudachi.so`) with DP JMdict fallback, plus bundled `kanjivg.bin` (`3.41 MiB`, `KVG1`) powering animated `StrokeOrderView`.

### 3. 100 ms Native NEON Auto-Rescan & Freeze Frame (`AutoRescanController`, `frame_diff.cpp`)
- Zero-copy RGBA8888 plane luma-tile SAD diff (**4.3 µs p50** on 1080×360 via NEON) with adaptive 25 Hz / 60 Hz polling, configurable settle window (50–500 ms, default **100 ms**), Sensitive/Balanced/Strict deadband presets, blinking-cursor oscillation masking, Levenshtein ≤ 1 OCR dedup, post-render baseline re-capture (`AUTO_MIRROR` loop prevention), and 1-tap `❄ Freeze Frame`.

### 4. Auto-TTS (`:core:tts`) & Google Helium AI Nuance (`:core:ai`)
- **Auto-TTS (`TtsCoordinator`)**: Supports **Local Offline Android TTS** (Japanese offline voice ranking + missing-voice installer intent), **Gemini TTS** (`gemini-3.8-flash-lite-tts` / `gemini-3.8-flash-tts`, all 30 voices), and **Google Cloud TTS** (Chirp3-HD / Neural2 / WaveNet) with 50 MB SHA-256 disk LRU cache, monthly soft-cap, audio ducking, 1-tap AnkiDroid audio export, and automatic fallback to Local TTS.
- **One-Tap "Explain with Google Helium" (`HeliumExplainClient` + `HeliumSheetView`)**: Direct OkHttp SSE client for `POST /v1beta/interactions` targeting **`gemini-helium`** (default; plus `gemini-3.5-flash-lite`, `gemini-4-neon`, `gemini-4-carbon`, or custom ID) with configurable `thinking_level`, optional multimodal JPEG crop toggle, 5-section structured Japanese nuance Markdown streaming, 500-entry SQLite LRU cache, and `AndroidKeyStore` AES-256-GCM encrypted `SecretStore` (excluded from cloud backup via `backup_rules.xml` & `data_extraction_rules.xml`).

### 5. Migaku-Beating Immersion UX & Full Non-Regression Parity
- **Overlay**: Floating `OverlayToolbar` (`● Auto`, `❄ Freeze`, `88% • 1T` comprehension HUD, `🔊`, `✦ Explain`, `≡ Log`), 5-state word underlines (`Unknown/Learning/Known/Tracked/Ignored`), **1T (`i+1`) spotlight glow**, Progressive Furigana (Off / Unknown+Learning / All), rolling 50-line `SessionLogDrawer` with JPEG thumbnails, Sumi `PresetBar` with `systemBarInsets`, and 3-finger stop.
- **Word Popup (`WordDetailView`)**: Pitch-colored headword + `PitchGraphView` + `Hatsuon`, 5-star frequency badge, 1-tap 5-state cycle, `✓ Anki` duplicate badge, cross-session `Seen N× · Mine?` smart nudge, `‹ Span / Span ›` boundary nudging, Kanji quick-chips with animated `StrokeOrderView`, recursive lookup breadcrumbs, and background 1-tap Anki mining with TTS audio.
- **SRS, Sync & Tools**: Pure-Kotlin **FSRS-7 (34w)** & **FSRS-6 (21w)**, Lapis-inspired `ReviewActivity` with undo, bidirectional **Jiten** sync + WorkManager outbox, **JPDB** sync, **AnkiDroid** (incl. mature-card Known-Word sync ≥21d) + **AnkiConnect** + `guiBrowse`, portable JSON/CSV vocab export/import, `TutorialActivity`, `LookupActivity` (`PROCESS_TEXT` + `SEND`), `HistoryActivity`, `DictionariesActivity`, `DiagnosticsActivity`, and 62 preferences in `SettingsActivity` with live Storage Breakdown.

---

## Native Performance & LLVM-MCA Summary

All hot C++20/NEON kernels in `native/gaku-native/` were verified with **LLVM-MCA 18.1.3** across `cortex-a76`, `cortex-x1`, and `skylake` — full assembly timelines and bottleneck diffs are documented in **[`docs/llvm_mca_report.md`](docs/llvm_mca_report.md)**:

| Kernel (`native/gaku-native/src/`) | `cortex-a76` Before | `cortex-a76` After | Speedup | Notes |
|---|---:|---:|---:|---|
| `luma_tile_sad` (`frame_diff.cpp`) | 10.04 cyc/px | **0.200 cyc/px** | **50.2×** | 8-row unrolled NEON (`4.3 µs` p50 on 1080×360) |
| `ocr_preproc_1to1` (`ocr_preproc.cpp`) | 72.20 cyc/px | **2.953 cyc/px** | **24.5×** | NEON `ld4`/`vfma`/`st3`, zero `fdiv` stalls |
| `ctc_row_argmax_f32` (`ocr_postproc.cpp`) | 6.09 cyc/el | **0.943 cyc/el** | **6.46×** | 4× NEON + single `vbase`, 0% dep bottleneck |
| `db_threshold_mask` (`ocr_postproc.cpp`) | 4.08 cyc/px | **0.892 cyc/px** | **4.57×** | 16-wide NEON `fcmgt`/`addv` |
| `kanji_branchless_find` (`gdict_index.cpp`) | 10.05 cyc/step | **8.040 cyc/step** | **1.25× + 0 miss** | Branchless `CSEL` (~105 cycles/lookup saved) |
| `jp_lex_decode_step` (`jp_lex.cpp`) | — | **7.59 cyc/char** | **2.77 IPC (92% peak)** | Order-preserving 1B kana / 2B CJK codec |

---

## Repository Structure (10 Gradle Modules)

```text
Gaku-redone/
├── app/                     # Android app (standard + huawei flavors, UI, capture, overlay, cards)
├── core/
│   ├── model/               # Pure Kotlin JVM domain models (Ocr, Words, Kana)
│   ├── fsrs/                # Pure Kotlin JVM FSRS-7 (34w) & FSRS-6 (21w) schedulers
│   ├── ocr/                 # PP-OCRv6 pipeline, KirinBackendSelector, OcrModelTierManager, GakuNative
│   ├── ocr-litert/          # LiteRT 2.5.0 CompiledModel backend & TfliteShapeInspector
│   ├── ocr-mindspore/       # Huawei Kirin DaVinci NPU MindSpore Lite backend (arm64-v8a)
│   ├── dictionary/          # Zero-copy GDK2 mmap Dictionary, Yomitan .gdict compiler, Sudachi, Deinflector
│   ├── srs/                 # LocalSrs, JitenSync, JPDB/Jiten parsers, ReviewService
│   ├── tts/                 # Local/Gemini/Google Cloud TTS, AudioCache, Keystore SecretStore
│   └── ai/                  # Google Helium (gemini-helium) SSE client, PromptBuilder, ExplainCache
├── native/
│   ├── gaku-native/         # C++20/NEON JNI library (GDK2, JP-Lex, Yomitan AST, Auto-Rescan, OCR ops, Kirin probe)
│   └── sudachi-jni/         # Rust sudachi.rs JNI tokenizer
├── tools/                   # GDK2 dictionary compiler, PP-OCRv6 optimizer/quantizer, KanjiVG builder
├── docs/                    # LLVM-MCA microarchitecture report, architecture & SRS design docs
└── dist/                    # APK_GUIDE.md & SHA256SUMS.txt (release APKs hosted on GitHub Releases)
```

---

## Building & Testing Locally

**Requirements:** JDK 17+, Android SDK 36, NDK `27.2.12479018`, CMake `3.31.6`.

```bash
# Run unit tests across all 10 modules (includes live host-JNI GDK2 tests)
./gradlew :core:fsrs:test :core:model:test :core:srs:testDebugUnitTest \
          :core:tts:testDebugUnitTest :core:ai:testDebugUnitTest \
          :core:ocr:testDebugUnitTest :core:ocr-litert:testDebugUnitTest \
          :core:ocr-mindspore:testDebugUnitTest :core:dictionary:testDebugUnitTest \
          :app:testStandardDebugUnitTest :app:testHuaweiDebugUnitTest

# Build all device-targeted signed release APKs
./gradlew :app:assembleStandardRelease :app:assembleHuaweiRelease
```
