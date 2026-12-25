# Gaku-redone (`v3.0.0-alpha2`) — Device-Targeted APK Download & Verification Guide

All APKs in this directory are signed (APK Signature Scheme v2), R8-minified (single-dex), 16 KB page-aligned (`zipalign -P 16` + `0x4000` ELF LOAD segments), **zero-GMS** (0 `com.google.android.gms.*` classes — works on Huawei HarmonyOS / EMUI, GrapheneOS, LineageOS, microG, and standard Android alike), and bundle **three zero-copy `mmap` assets (0 MB extracted on device)**:
- **`assets/sudachi/system_compact.gsd`** (`16.25 MiB`, `GSD1` format — built-in default offline `Sudachi.rs` morphological tokenizer, 6.77× smaller than stock 115.3 MB `system_small.dic`, 100% 126-sentence parity)
- **`assets/dict/gaku.gdict`** (`11.12 MiB`, `GDK2` `--compressed-keys` — all 219,375 JMdict entries, 124,137 Kanjium pitch accents, and 13,108 KANJIDIC2 kanji)
- **`assets/kanjivg/kanjivg.bin`** (`2.69 MiB`, `KVG2` Zstd-19 — all 6,703 kanji stroke animations)
- Plus FP16 JP-pruned PP-OCRv6 LiteRT 2.5 models (`12.41 MiB`) and `-59.6%` shrunken `libgaku_sudachi.so` (`0.92 MiB` arm64).

## Which APK Should You Install?

| APK File | Package ID | Size (MiB / MB) | Target Devices | OCR Acceleration |
|---|---|---|---|---|
| **[`gaku-redone-standard-arm64-v8a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-arm64-v8a.apk)** *(Recommended for most phones & tablets)* | `app.gaku.reader` (`v3.0.0-alpha2`, code `2012`) | **60.39 MiB** (63.32 MB) | Modern 64-bit ARM Android phones & tablets (Qualcomm Snapdragon, MediaTek Dimensity, Samsung Exynos, Google Tensor, and Huawei Kirin on LiteRT) | LiteRT 2.5.0 ML Drift GPU → XNNPACK-FP16 |
| **[`gaku-redone-huawei-kirin-arm64-v8a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-huawei-kirin-arm64-v8a.apk)** *(Best for Huawei Kirin flagship devices)* | `app.gaku.reader.huawei` (`v3.0.0-alpha2-huawei`, code `2010`) | **98.21 MiB** (102.99 MB) | Huawei / Honor Kirin 980 / 990 / 9000 / 9000S / 9010 / 9020 / 9030 devices with HiAI DaVinci NPU | 3-Tier: Kirin DaVinci NPU (MindSpore `.ms`) → LiteRT 2.5.0 GPU → XNNPACK-FP16 |
| **[`gaku-redone-standard-armeabi-v7a.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-armeabi-v7a.apk)** | `app.gaku.reader` (`v3.0.0-alpha2`, code `2011`) | **56.36 MiB** (59.09 MB) | Older 32-bit ARM Android 9+ devices | LiteRT 2.5.0 GPU → XNNPACK |
| **[`gaku-redone-standard-x86_64.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-x86_64.apk)** | `app.gaku.reader` (`v3.0.0-alpha2`, code `2013`) | **63.81 MiB** (66.91 MB) | x86_64 Android tablets, Chromebooks (ARC++ / ARCVM), and Android Emulators | LiteRT 2.5.0 XNNPACK-FP16 (automatic SwiftShader guard) |
| **[`gaku-redone-standard-universal.apk`](https://github.com/ExecuteOrd66/Gaku-redone/raw/apks/v3.0.0-alpha2/gaku-redone-standard-universal.apk)** | `app.gaku.reader` (`v3.0.0-alpha2`, code `2010`) | **86.14 MiB** (90.32 MB) | Any Android 9+ device when unsure of CPU architecture (bundles `arm64-v8a`, `armeabi-v7a`, `x86_64`) | LiteRT 2.5.0 ML Drift GPU → XNNPACK-FP16 |

> **Note:** `app.gaku.reader` (`standard`) and `app.gaku.reader.huawei` (`huawei`) use distinct package IDs and can be installed side-by-side for A/B testing on Huawei devices.

## Total On-Device Footprint vs. `gaku-next` (with Sudachi)

| Build | APK Size | Extracted Disk Data | Total On-Device Footprint | Delta vs. `gaku-next` + Sudachi (`280.3 MB`) |
|---|---:|---:|---:|---:|
| `gaku-next` (`v2.4.0-test6` + Sudachi) | 101.9 MB | +63.1 MB (`gaku_dict.db`) + 115.3 MB (`system_small.dic`) | **280.3 MB** | Baseline |
| **`gaku-redone-standard-arm64-v8a.apk`** | **63.32 MB** (60.39 MiB) | **0 MB** (`gaku.gdict` + `system_compact.gsd` + `kanjivg.bin` zero-copy `mmap`) | **63.32 MB** | **-217.0 MB (-77.4%)** |
| **`gaku-redone-standard-armeabi-v7a.apk`** | **59.09 MB** (56.36 MiB) | **0 MB** | **59.09 MB** | **-221.2 MB (-78.9%)** |
| **`gaku-redone-standard-x86_64.apk`** | **66.91 MB** (63.81 MiB) | **0 MB** | **66.91 MB** | **-213.4 MB (-76.1%)** |
| **`gaku-redone-standard-universal.apk`** | **90.32 MB** (86.14 MiB) | **0 MB** | **90.32 MB** | **-190.0 MB (-67.8%)** |
| **`gaku-redone-huawei-kirin-arm64-v8a.apk`** | **102.99 MB** (98.21 MiB) | **0 MB** | **102.99 MB** | **-177.3 MB (-63.3%)** |

*(Even compared to `v3.0.0-alpha1` without Sudachi at `60.62 MiB`, `v3.0.0-alpha2` is **`-0.23 MiB` smaller** while shipping full offline `Sudachi.rs` built in out of the box!)*

## Top-15 Largest Files (`gaku-redone-standard-arm64-v8a.apk`)

| # | APK Size | Method | Entry |
|---:|---:|---|---|
| 1 | **16.25 MiB** (17,042,193 B) | Stored (0%) | `assets/sudachi/system_compact.gsd` |
| 2 | **11.12 MiB** (11,662,104 B) | Stored (0%) | `assets/dict/gaku.gdict` |
| 3 | **7.61 MiB** (7,984,336 B) | Stored (0%) | `assets/models/ppocrv6_small_rec_640_jp_fp16.tflite` |
| 4 | **5.90 MiB** (6,181,944 B) | Stored (0%) | `lib/arm64-v8a/libLiteRt.so` |
| 5 | **4.78 MiB** (5,012,352 B) | Stored (0%) | `assets/models/ppocrv6_small_det_736_fp16.tflite` |
| 6 | **4.02 MiB** (4,218,336 B) | Stored (0%) | `lib/arm64-v8a/libLiteRtClGlAccelerator.so` |
| 7 | **3.42 MiB** (3,581,804 B) | Stored (0%) | `classes.dex` *(single-dex R8, down from 16.55 MiB)* |
| 8 | **2.69 MiB** (2,823,609 B) | Stored (0%) | `assets/kanjivg/kanjivg.bin` *(KVG2, 0 MB extracted)* |
| 9 | **1.23 MiB** (1,292,904 B) | Stored (0%) | `lib/arm64-v8a/libc++_shared.so` |
| 10 | **0.92 MiB** (966,256 B) | Stored (0%) | `lib/arm64-v8a/libgaku_sudachi.so` *(-59.6% shrunk)* |
| 11 | **0.82 MiB** (862,256 B) | Stored (0%) | `lib/arm64-v8a/libgaku_native.so` |
| 12 | **0.78 MiB** (815,740 B) | Stored (0%) | `resources.arsc` *(-21.5% shrunk)* |
| 13 | **0.23 MiB** (237,240 B) | Stored (0%) | `lib/arm64-v8a/liblitert_jni.so` |
| 14 | **0.04 MiB** (41,409 B) | Deflated | `okhttp3/internal/publicsuffix/publicsuffixes.gz` |
| 15 | **0.02 MiB** (16,808 B) | Deflated | `assets/models/ppocrv6_dict_jp.txt` |

Legacy SQLite `gaku_dict.db` is **completely absent** from all 5 APKs.

## Install via ADB

```bash
# Modern ARM64 Android phone
adb install -r gaku-redone-standard-arm64-v8a.apk

# Huawei Kirin device (NPU + LiteRT 2.5)
adb install -r gaku-redone-huawei-kirin-arm64-v8a.apk

# Verify SHA-256 checksums before installing
sha256sum -c SHA256SUMS.txt
```

## SHA-256 Checksums

See [`SHA256SUMS.txt`](./SHA256SUMS.txt):

```text
3d88a1d47a6bb42bea23b486f7cd2f66ae4675770ab84e37bd6eb730999ed119  gaku-redone-standard-arm64-v8a.apk
edfbf081d4f8a9e4b4664424afab30f87f135ed86d502f0771bb5639fbee6db1  gaku-redone-standard-armeabi-v7a.apk
0c5cae5fb5eabc24f52fc1200bde0b260f3eb821fc1252698418c9a821838e22  gaku-redone-standard-x86_64.apk
abbb00b660974c6ae3a9d1cb03d7e9720889f2c78ec374c2f6750487d9a2960a  gaku-redone-standard-universal.apk
f75069b18538a0420b0cf65396409e89113692166bc2caceb63846875e7ad211  gaku-redone-huawei-kirin-arm64-v8a.apk
```

## Automatic Updates via Obtainium

Gaku-redone releases are fully compatible with **[Obtainium](https://obtainium.imranr.dev/)**:
- **1-Tap Setup**: Open `obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone`
- **Auto-Detection**: Standardized naming (`Gaku-v{version}-{abi}.apk` / `Gaku-v{version}-universal.apk`) allows Obtainium to automatically download the correct ABI matching your device.

## In-App BSDIFF Delta Updates

Gaku-redone includes a streaming **BSDIFF40 delta update engine** (`BspatchEngine`):
- Download tiny delta patches (typically **2–4 MB** instead of 60+ MB full APK).
- High performance, constant-memory O(1) streaming patch application in 64 KB buffers.
- SHA-256 verification guarantees byte-identical reconstruction before launching the Android PackageInstaller via FileProvider.
- Check anytime from **Settings → Updates & About → Check for updates**.
- Generate patches for releases using `python3 tools/make_delta_patch.py`.
