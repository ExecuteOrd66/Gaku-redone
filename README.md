# Gaku-redone (`v3.0.0-alpha2`)

**Gaku-redone** is a ground-up, zero-GMS Japanese on-screen OCR reader, zero-copy dictionary engine, built-in offline `Sudachi.rs` morphological tokenizer, and immersion SRS mining suite for Android (API 28–36) — combining the best architecture of **`gaku-next`** (clean 10-module Kotlin + Rust/C++ JNI, Sumi Ink & Washi Paper Material 3 UI, FSRS-7/6 offline SRS, Jiten/JPDB/AnkiDroid/AnkiConnect) and **`Gaku`** (Sumi `PresetBar` with Instant toggle, dashboard quick-lookup, interactive tutorial), upgraded with **LiteRT 2.5.0 + Huawei Kirin 3-Tier NPU/GPU/CPU acceleration**, **R8 single-dex minification (`16.55 → 3.42 MiB`)**, **built-in zero-extraction `GSD1` `Sudachi.rs` (`16.25 MiB` vs 115.3 MB stock)**, **unified `GDK2` `--compressed-keys` `.gdict` (`11.12 MiB`)**, **`KVG2` zero-extraction KanjiVG (`2.69 MiB`)**, **100 ms native NEON Auto-Rescan**, **precision kanji-aligned horizontal & vertical furigana**, **Auto-TTS (Local / Gemini / Google Cloud)**, **Google Helium (`gemini-helium`) sentence nuance explanations**, and **Migaku-beating immersion tools**.

> **100% Zero-GMS Verified**: `dexdump` confirms **0 `com.google.android.gms.*` classes** in both `standard` and `huawei` APKs — runs identically on standard Android, Huawei HarmonyOS / EMUI, GrapheneOS, LineageOS, and microG.

---

## Download — Device-Targeted APKs (`v3.0.0-alpha2`)

All release APKs are signed, R8 single-dex minified, 16 KB page-aligned (`zipalign -P 16` + `0x4000` ELF LOAD segments), and bundle **three zero-copy `mmap` assets with 0 MB extracted on device**: **`system_compact.gsd`** (`16.25 MiB` built-in default `Sudachi.rs`), **`gaku.gdict`** (`11.12 MiB`), and **`kanjivg.bin`** (`2.69 MiB`) — cutting total on-device storage by **77.4%** vs `gaku-next` with Sudachi (`280.3 MB` → **`63.32 MB`**) while being **smaller** than `v3.0.0-alpha1` even after adding built-in Sudachi!

Download from the **[v3.0.0-alpha2 GitHub Release](https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v3.0.0-alpha2)** (see [`dist/APK_GUIDE.md`](dist/APK_GUIDE.md) and [`dist/SHA256SUMS.txt`](dist/SHA256SUMS.txt)):

| APK | Package ID | Size | On-Device Footprint (vs `gaku-next` + Sudachi `280.3 MB`) | Best For |
|---|---|---:|---:|---|
| **[`gaku-redone-standard-arm64-v8a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-arm64-v8a.apk)** *(Recommended)* | `app.gaku.reader` | **60.39 MiB** (63.32 MB) | **63.32 MB (-77.4%)** | Modern 64-bit ARM phones & tablets (Snapdragon, Dimensity, Exynos, Tensor, and Kirin via LiteRT 2.5) |
| **[`gaku-redone-huawei-kirin-arm64-v8a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-huawei-kirin-arm64-v8a.apk)** | `app.gaku.reader.huawei` | **98.21 MiB** (102.99 MB) | **102.99 MB (-63.3%)** | Huawei / Honor Kirin 980–9030 devices (adds Tier 1 HiAI DaVinci NPU MindSpore `.ms` + LiteRT 2.5 fallback) |
| **[`gaku-redone-standard-armeabi-v7a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-armeabi-v7a.apk)** | `app.gaku.reader` | **56.36 MiB** (59.09 MB) | **59.09 MB (-78.9%)** | Older 32-bit ARM Android 9+ devices |
| **[`gaku-redone-standard-x86_64.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-x86_64.apk)** | `app.gaku.reader` | **63.81 MiB** (66.91 MB) | **66.91 MB (-76.1%)** | x86_64 tablets, Chromebooks (ARC++/ARCVM), Android Emulators |
| **[`gaku-redone-standard-universal.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-universal.apk)** | `app.gaku.reader` | **86.14 MiB** (90.32 MB) | **90.32 MB (-67.8%)** | Universal all-ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`) |

### 📲 Obtainium 1-Tap Installation & Auto-Updates

Gaku-redone fully supports **[Obtainium](https://obtainium.imranr.dev/)** for seamless GitHub Release tracking and updates:
- **1-Tap Deep Link**: [Open in Obtainium (`obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone`)](obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone)
- **Automatic ABI Detection**: APK asset naming (`Gaku-v{version}-{abi}.apk` / `Gaku-v{version}-universal.apk`) allows Obtainium to automatically download the exact architecture for your phone (`arm64-v8a`, `armeabi-v7a`, `x86_64`).

### ⚡ In-App BSDIFF Delta Updates

Gaku-redone features a built-in streaming **BSDIFF40 delta update engine**:
- **95%+ Bandwidth Savings**: Upgrades between releases only download small delta `.patch` files (typically **2–4 MB** instead of 60+ MB full APK).
- **Constant Memory O(1)**: Reconstructs target APKs in 64 KB streaming buffers directly from the installed base APK via FileProvider and Apache Commons BZip2.
- **SHA-256 Verified**: Strict cryptographic verification guarantees byte-for-byte fidelity before invoking Android's `PackageInstaller`.
- **In-App Check**: Tap **Settings → Updates & About → Check for updates** at any time.

---

## Wave 4 Size & Compression Wins (`v3.0.0-alpha2`)

| Optimization | Before | After (`v3.0.0-alpha2`) | Savings / Parity |
|---|---:|---:|---|
| **R8 Single-Dex & Resource Shrinking** | `16.55 MiB` (2 dex) + `0.99 MiB` res | **`3.42 MiB`** (1 dex) + **`0.78 MiB`** res | **-13.34 MiB (-79.4% DEX, -21.5% res)** |
| **Built-in Default `Sudachi.rs` (`GSD1`)** | `115.31 MB` (`109.96 MiB` disk download) | **`16.25 MiB`** (`0 MB` extracted, APK `mmap`) | **6.77× smaller, 100% 126-sentence parity (Modes A/B/C + Jiten), `1 ms` load** |
| **Shrunken `libgaku_sudachi.so`** | `2.28 MiB` (`arm64-v8a`) | **`0.92 MiB`** (`arm64`), `0.64 MiB` (`v7a`), `1.05 MiB` (`x86_64`) | **-59.6% (`-1.36 MiB`), 16 KB `0x4000` ELF aligned** |
| **`gaku.gdict` (`GDK2` `--compressed-keys`)** | `60.21 MiB` SQLite (`12.13 MiB` alpha1) | **`11.12 MiB`** (`0 MB` extracted, APK `mmap`) | **5.41× smaller than SQLite (-1.01 MiB vs alpha1), 100% parity** |
| **`kanjivg.bin` (`KVG2` Zstd-19 + 16 KB dict)** | `3.41 MiB` APK + `3.41 MiB` disk | **`2.69 MiB`** (`0 MB` extracted, APK `mmap`) | **-0.72 MiB APK / -4.13 MiB on-device, 100% 6,703-glyph parity** |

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

### 2. Zero-Copy `GDK2` Dictionary, Built-in `GSD1` `Sudachi.rs` & `KVG2` KanjiVG (`native/gaku-native/`, `native/sudachi-jni/`, `:core:dictionary`)
- **Unified `GDK2` (`.gdict`) Dictionary (`assets/dict/gaku.gdict`)**:
  - Replaces the legacy `60.21 MiB` (`63,139,840 B`) SQLite `gaku_dict.db` with a custom OpenZL-inspired **`GDK2`** `--compressed-keys` binary container Stored uncompressed in the APK for direct `AssetManager.openFd()` `mmap`.
  - **Size**: **`11.12 MiB` (`11,662,104 B`)** — **5.41× smaller** than SQLite + **0 bytes extracted on device**.
  - **Coverage**: All **219,375 JMdict entries** (500,625 forms, 254,954 senses, 12,855 reading restrictions), **124,137 Kanjium pitch accents**, and **13,108 KANJIDIC2 kanji** (incl. 303 non-BMP kanji) — verified **100.00% exact parity** against SQLite.
  - **Format**: Order-preserving `JP-Lex` (`JPK1`) Japanese encoding (1 B kana = 3× smaller, 2 B CJK = 1.5× smaller), O(1) 8-byte `EntryMeta2` hot metadata (**5.3 ns/query** — zero Zstd decode during DP sentence parsing), Dual-Stream Columnar 16 KB Zstd-19 frames with separate trained JP/EN dictionaries.
- **Built-in Zero-Extraction Default `Sudachi.rs` (`assets/sudachi/system_compact.gsd`, `GSD1`)**:
  - Compresses official Apache-2.0 `sudachi-dictionary-20261015-small` (`115.31 MB` / `109.96 MiB`) down to **`16.25 MiB` (`17,042,193 B`)** — **6.77× smaller**, **0 MB extracted on device** via `SudachiNative.openFd()` (`Storage::from_raw_fd_range`), **`1 ms` load time**, and **`< 1 ms/sentence`** warm latency.
  - Uses lossless row/col-deduplicated 2D-delta Zstd-19 `ConnMatrix` (`68.23 → 5.63 MiB`), `JP-Lex` `yada` DoubleArrayTrie (`5.20 MiB`), inlined contiguous `EntryId` ranges (`0.00 MiB`), and 5-stream Columnar `WordInfo` frames with a 32 KB trained Zstd dictionary (`4.09 MiB`).
  - Verified **100.00% exact parity across all 126 benchmark sentences** (21 official + 105 diverse VN/manga/news/keigo corpus across Modes A, B, C & Jiten merge). Automatically upgrades if the user installs full `system_small.dic`, and falls back cleanly to DP if disabled.
  - **Shrunken `libgaku_sudachi.so`**: Trimmed `regex`/`fancy-regex`/`aho-corasick`/`libloading`/`csv`/`dic::build`, `panic = "abort"`, `lto = "fat"`, `opt-level = "z"`, decode-only C `zstd.c` — **`0.92 MiB` (`arm64-v8a`, `-59.6%`)**, `0.64 MiB` (`armeabi-v7a`), `1.05 MiB` (`x86_64`), all 16 KB (`0x4000`) ELF aligned.
- **Zero-Extraction `KVG2` KanjiVG (`assets/kanjivg/kanjivg.bin`)**:
  - **`2.69 MiB` (`2,823,609 B`)** with 16 KB trained Zstd-19 dictionary + 452 × 16 KB frames decoded directly from APK `openFd` `mmap` via `GakuNative.nativeZstdDecompress` (**0 MB extracted on device**, 16-slot LRU cache, 100% byte-identical across all 6,703 glyphs).
- **On-Device Yomitan `.zip` → `.gdict` Compiler (`ImportedDictionaries`)**: Compiles imported bilingual, monolingual, and `term_meta` frequency/pitch Yomitan archives on device into compact `GDK2-YOMITAN` Binary AST `.gdict` files (`filesDir/dicts/<id>.gdict`) with instant `File.delete()` removal (zero SQLite `VACUUM`).

### 3. 100 ms Native NEON Auto-Rescan & Freeze Frame (`AutoRescanController`, `frame_diff.cpp`)
- Zero-copy RGBA8888 plane luma-tile SAD diff (**4.3 µs p50** on 1080×360 via NEON) with adaptive 25 Hz / 60 Hz polling, configurable settle window (50–500 ms, default **100 ms**), Sensitive/Balanced/Strict deadband presets, blinking-cursor oscillation masking, Levenshtein ≤ 1 OCR dedup, post-render baseline re-capture (`AUTO_MIRROR` loop prevention), and 1-tap `❄ Freeze Frame`.

### 4. Auto-TTS (`:core:tts`) & Google Helium AI Nuance (`:core:ai`)
- **Auto-TTS (`TtsCoordinator`)**: Supports **Local Offline Android TTS** (Japanese offline voice ranking + missing-voice installer intent), **Gemini TTS** (`gemini-3.8-flash-lite-tts` / `gemini-3.8-flash-tts`, all 30 voices), and **Google Cloud TTS** (Chirp3-HD / Neural2 / WaveNet) with 50 MB SHA-256 disk LRU cache, monthly soft-cap, audio ducking, 1-tap AnkiDroid audio export, and automatic fallback to Local TTS.
- **One-Tap "Explain with Google Helium" (`HeliumExplainClient` + `HeliumSheetView`)**: Direct OkHttp SSE client for `POST /v1beta/interactions` targeting **`gemini-helium`** (default; plus `gemini-3.5-flash-lite`, `gemini-4-neon`, `gemini-4-carbon`, or custom ID) with configurable `thinking_level`, optional multimodal JPEG crop toggle, 5-section structured Japanese nuance Markdown streaming, 500-entry SQLite LRU cache, and `AndroidKeyStore` AES-256-GCM encrypted `SecretStore` (excluded from cloud backup via `backup_rules.xml` & `data_extraction_rules.xml`).

### 5. Migaku-Beating Immersion UX & Full Non-Regression Parity
- **Overlay**: Floating `OverlayToolbar` (`● Auto`, `❄ Freeze`, `88% • 1T` comprehension HUD, `🔊`, `✦ Explain`, `≡ Log`), 5-state word underlines (`Unknown/Learning/Known/Tracked/Ignored`), **1T (`i+1`) spotlight glow**, **Precision Kanji-Aligned Horizontal & Vertical (Tategaki) Progressive Furigana** (`RubyAligner`, Off / Unknown+Learning / All), rolling 50-line `SessionLogDrawer` with JPEG thumbnails, Sumi `PresetBar` with `systemBarInsets`, and 3-finger stop.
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
├── app/                     # Android app (standard + huawei flavors, R8, UI, capture, overlay, cards)
├── core/
│   ├── model/               # Pure Kotlin JVM domain models (Ocr, Words, Kana)
│   ├── fsrs/                # Pure Kotlin JVM FSRS-7 (34w) & FSRS-6 (21w) schedulers
│   ├── ocr/                 # PP-OCRv6 pipeline, KirinBackendSelector, OcrModelTierManager, GakuNative
│   ├── ocr-litert/          # LiteRT 2.5.0 CompiledModel backend & TfliteShapeInspector
│   ├── ocr-mindspore/       # Huawei Kirin DaVinci NPU MindSpore Lite backend (arm64-v8a)
│   ├── dictionary/          # Zero-copy GDK2 mmap Dictionary, GSD1 Sudachi.rs, Yomitan .gdict compiler, Deinflector
│   ├── srs/                 # LocalSrs, JitenSync, JPDB/Jiten parsers, ReviewService
│   ├── tts/                 # Local/Gemini/Google Cloud TTS, AudioCache, Keystore SecretStore
│   └── ai/                  # Google Helium (gemini-helium) SSE client, PromptBuilder, ExplainCache
├── native/
│   ├── gaku-native/         # C++20/NEON JNI library (GDK2, JP-Lex, Yomitan AST, Auto-Rescan, OCR ops, Zstd, Kirin probe)
│   └── sudachi-jni/         # Shrunken Rust sudachi.rs JNI tokenizer w/ GSD1 zero-copy mmap reader
├── tools/                   # GDK2 dictionary compiler, GSD1 Sudachi compressor, PP-OCRv6 optimizer, KVG2 KanjiVG builder
├── docs/                    # LLVM-MCA microarchitecture report, architecture & SRS design docs
└── dist/                    # APK_GUIDE.md & SHA256SUMS.txt (release APKs hosted on GitHub Releases)
```

---

## Building & Testing Locally

**Requirements:** JDK 17+, Android SDK 36, NDK `27.2.12479018`, CMake `3.31.6`.

```bash
# Run unit tests across all 10 modules (includes live host-JNI GDK2 & GSD1 Sudachi.rs tests)
./gradlew :core:fsrs:test :core:model:test :core:srs:testDebugUnitTest \
          :core:tts:testDebugUnitTest :core:ai:testDebugUnitTest \
          :core:ocr:testDebugUnitTest :core:ocr-litert:testDebugUnitTest \
          :core:dictionary:testDebugUnitTest \
          :app:testStandardDebugUnitTest :app:testHuaweiDebugUnitTest

# Build all 5 device-targeted signed R8-minified release APKs
./gradlew :app:assembleStandardRelease :app:assembleHuaweiRelease
```
