# Gaku-redone — Device-Targeted APK Download & Verification Guide

All APKs in this directory are signed, 16 KB page-aligned (`zipalign -P 16`), **zero-GMS** (0 `com.google.android.gms.*` classes — works on Huawei HarmonyOS / EMUI, GrapheneOS, LineageOS, microG, and standard Android alike), and bundle the zero-copy `mmap` **`gaku.gdict`** (`12.13 MiB`, **0 MB extracted on device**) plus `kanjivg.bin` (`3.41 MiB`) and FP16 JP-pruned PP-OCRv6 LiteRT 2.5 models (`12.41 MiB`).

## Which APK Should You Install?

| APK File | Package ID | Size (MiB / MB) | Target Devices | OCR Acceleration |
|---|---|---|---|---|
| **`gaku-redone-standard-arm64-v8a.apk`** *(Recommended for most phones & tablets)* | `app.gaku.reader` (`v3.0.0-alpha1`, code `2002`) | **60.60 MiB** (63.54 MB) | Modern 64-bit ARM Android phones & tablets (Qualcomm Snapdragon, MediaTek Dimensity, Samsung Exynos, Google Tensor, and Huawei Kirin on LiteRT) | LiteRT 2.5.0 ML Drift GPU → XNNPACK-FP16 |
| **`gaku-redone-huawei-kirin-arm64-v8a.apk`** *(Best for Huawei Kirin flagship devices)* | `app.gaku.reader.huawei` (`v3.0.0-alpha1-huawei`, code `2000`) | **98.43 MiB** (103.21 MB) | Huawei / Honor Kirin 980 / 990 / 9000 / 9000S / 9010 / 9020 / 9030 devices with HiAI DaVinci NPU | 3-Tier: Kirin DaVinci NPU (MindSpore `.ms`) → LiteRT 2.5.0 GPU → XNNPACK-FP16 |
| **`gaku-redone-standard-armeabi-v7a.apk`** | `app.gaku.reader` (`v3.0.0-alpha1`, code `2001`) | **56.00 MiB** (58.72 MB) | Older 32-bit ARM Android 9+ devices | LiteRT 2.5.0 GPU → XNNPACK |
| **`gaku-redone-standard-x86_64.apk`** | `app.gaku.reader` (`v3.0.0-alpha1`, code `2003`) | **64.10 MiB** (67.21 MB) | x86_64 Android tablets, Chromebooks (ARC++ / ARCVM), and Android Emulators | LiteRT 2.5.0 XNNPACK-FP16 (automatic SwiftShader guard) |
| **`gaku-redone-standard-universal.apk`** | `app.gaku.reader` (`v3.0.0-alpha1`, code `2000`) | **88.59 MiB** (92.89 MB) | Any Android 9+ device when unsure of CPU architecture (bundles `arm64-v8a`, `armeabi-v7a`, `x86_64`) | LiteRT 2.5.0 ML Drift GPU → XNNPACK-FP16 |

> **Note:** `app.gaku.reader` (`standard`) and `app.gaku.reader.huawei` (`huawei`) use distinct package IDs and can be installed side-by-side for A/B testing on Huawei devices.

## Total On-Device Footprint vs. `gaku-next`

| Build | APK Size | Extracted Dictionary Disk | Total On-Device Footprint | Delta vs. `gaku-next` |
|---|---:|---:|---:|---:|
| `gaku-next` (`v2.4.0-test6`, legacy SQLite) | 101.9 MB | +63.1 MB (`gaku_dict.db`) | **~165.0 MB** | Baseline |
| **`gaku-redone-standard-arm64-v8a.apk`** | **63.54 MB** (60.60 MiB) | **0 MB** (zero-copy `mmap` `gaku.gdict`) | **63.54 MB** | **-101.5 MB (-61.5%)** |
| **`gaku-redone-standard-armeabi-v7a.apk`** | **58.72 MB** (56.00 MiB) | **0 MB** | **58.72 MB** | **-106.3 MB (-64.4%)** |
| **`gaku-redone-standard-x86_64.apk`** | **67.21 MB** (64.10 MiB) | **0 MB** | **67.21 MB** | **-97.8 MB (-59.3%)** |
| **`gaku-redone-standard-universal.apk`** | **92.89 MB** (88.59 MiB) | **0 MB** | **92.89 MB** | **-72.1 MB (-43.7%)** |
| **`gaku-redone-huawei-kirin-arm64-v8a.apk`** | **103.21 MB** (98.43 MiB) | **0 MB** | **103.21 MB** | **-61.8 MB (-37.4%)** |

*(Optional: Installing a smaller OCR model tier like `compact_w8` or `ultra_lite`, or enabling R8 minification for Play/GitHub release builds, reduces footprint even further.)*

## Payload Breakdown (Release APKs)

- **`assets/dict/gaku.gdict`**: `12,724,312` bytes (`12.13 MiB`), **Stored (0% deflate)** for zero-copy `mmap` via `AssetManager.openFd()`. Contains all 219,375 JMdict entries, 124,137 Kanjium pitch accents, and 13,108 KANJIDIC2 kanji. Legacy `gaku_dict.db` is **completely absent**.
- **`assets/kanjivg/kanjivg.bin`**: `3,576,989` bytes (`3.41 MiB`, `KVG1` format), Stored.
- **`assets/models/` (`standard`)**: `12.41 MiB` total — `ppocrv6_small_det_736_fp16.tflite` (4.78 MiB), `ppocrv6_small_rec_640_jp_fp16.tflite` (7.61 MiB), `ppocrv6_dict_jp.txt` (30.6 KB), `model_tiers.json` (9.7 KB). Zero `.ms` files.
- **`assets/models/` (`huawei`)**: Same LiteRT 2.5 FP16 models (`12.45 MiB` incl. `ppocrv6_dict_full.txt`) + Huawei-only Kirin DaVinci NPU MindSpore models (`ppocrv6_small_det_736.ms` 9.42 MiB + `ppocrv6_small_rec_640.ms` 20.14 MiB).
- **Native libraries (`lib/<abi>/`)**: `libgaku_native.so` (16 KB ELF `0x4000` LOAD-aligned across all 3 ABIs), `libgaku_sudachi.so`, `libLiteRt.so`, `libLiteRtClGlAccelerator.so`, `liblitert_jni.so`, `libc++_shared.so`, `libdatastore_shared_counter.so` (plus `libmindspore-lite*.so` & `libhiai*.so` in `huawei` only).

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
87066ea8de6d85dc64afbf3081bc4214dbed6a443a190ee897415882241cdca1  gaku-redone-standard-arm64-v8a.apk
51a09e53fcaf86a540d532e35cbee65afaf87c861f9c997a1f6dc929664e1d7a  gaku-redone-standard-armeabi-v7a.apk
7cf236f8e51e10e464e60b5bd01113c07ba9e4266aa319790013f74ce7658d75  gaku-redone-standard-x86_64.apk
b6b7b9c56012aa1fbe0c9599ff4d05bc17b92476f60669125aeb570983e2cd27  gaku-redone-standard-universal.apk
5ea35048c2c798bf0ddaa46f5804bf77e35ec03ca02aa528450016043da2556b  gaku-redone-huawei-kirin-arm64-v8a.apk
```
