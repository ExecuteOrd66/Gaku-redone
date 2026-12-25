# Obtainium Setup & Release Pipeline Guide

This document details the configuration for **[Obtainium](https://obtainium.imranr.dev/)** and the **BSDIFF40 In-App Delta Update Pipeline** in Gaku-redone.

---

## 1. Obtainium Setup Guide

[Obtainium](https://obtainium.imranr.dev/) allows Android users to install and track updates directly from GitHub Releases, bypassing third-party app stores while preserving zero-GMS independence.

### 1-Tap Deep Link
Users who already have Obtainium installed can add Gaku-redone with a single tap:
```text
obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone
```
In Gaku-redone, this is accessible from **Settings → Updates & About → Open in Obtainium**.

### Manual Setup in Obtainium
1. Open **Obtainium** and tap **Add App**.
2. Set **App Source URL** to:
   ```text
   https://github.com/ExecuteOrd66/Gaku-redone
   ```
3. Tap **Add**. Obtainium will query GitHub Releases, parse the latest release assets, and prompt you to download the APK matching your device's CPU architecture.

---

## 2. Release APK Naming Conventions

To ensure Obtainium automatically selects the correct binary for each user's hardware without prompting manual choices, release APKs follow standardized naming in `app/build.gradle.kts`:

| File Pattern | Target CPU Architecture | Hardware / Device Type |
|---|---|---|
| `Gaku-v{version}-arm64-v8a.apk` | 64-bit ARM (ARMv8 / AArch64) | Modern Snapdragon, Dimensity, Tensor, Exynos, Kirin *(Recommended)* |
| `Gaku-v{version}-armeabi-v7a.apk` | 32-bit ARM (ARMv7-A) | Legacy Android 9+ 32-bit devices |
| `Gaku-v{version}-x86_64.apk` | 64-bit x86 | Android emulators, ChromeOS (ARCVM), Intel/AMD tablets |
| `Gaku-v{version}-universal.apk` | Universal (all ABIs) | Safe fallback for any device architecture |
| `Gaku-v{version}-huawei-arm64-v8a.apk` | 64-bit ARM (Huawei EMUI/HarmonyOS) | Kirin 980–9030 devices with MindSpore Lite NPU |

Obtainium matches the ABI tokens (`arm64-v8a`, `armeabi-v7a`, `x86_64`) against `android.os.Build.SUPPORTED_ABIS`.

---

## 3. In-App BSDIFF Delta Update Engine

For users without Obtainium or who prefer updating from within the app, Gaku-redone includes a native streaming delta update engine (`app.gaku.updater.BspatchEngine` and `app.gaku.updater.UpdateManager`).

### How It Works:
1. **Delta Check**: The user taps **Settings → Updates & About → Check for updates** (or the app performs a background check).
2. **Asset Resolution**:
   - Computes the SHA-256 of the currently installed APK (`context.applicationInfo.sourceDir`).
   - Queries GitHub Releases for a matching `.patch` file (e.g. `Gaku-v3.0.0-alpha2-from-v3.0.0-alpha1-arm64-v8a.patch`).
   - If a matching patch exists, the app downloads **only the patch** (~2–4 MB, an average **95%+ bandwidth reduction** compared to the 60+ MB full APK).
   - If no patch matches (e.g., jump across multiple major versions or custom build), it falls back seamlessly to the full APK.
3. **Constant-Memory Patching**:
   - `BspatchEngine` reads the installed APK directly via `RandomAccessFile` in 64 KB buffers.
   - Decompresses control, diff, and extra streams simultaneously using Apache Commons `BZip2CompressorInputStream`.
   - Writes the reconstructed APK to `cacheDir/updates/` with O(1) heap allocation.
4. **Cryptographic Verification**:
   - Calculates the SHA-256 hash of the reconstructed APK on the fly.
   - Compares it strictly against the release metadata (`SHA256SUMS.txt` or `update-manifest.json`).
5. **Package Installation**:
   - Grants read URI permission using `FileProvider` (`${applicationId}.fileprovider`).
   - Launches Android's `PackageInstaller` (`Intent.ACTION_VIEW` with MIME `application/vnd.android.package-archive`).

---

## 4. Generating Delta Patches for GitHub Releases

The CLI tool [`tools/make_delta_patch.py`](../tools/make_delta_patch.py) automates patch creation between release tags.

### Single Pair:
```bash
python3 tools/make_delta_patch.py \
    --old-apk releases/v3.0.0-alpha1/Gaku-v3.0.0-alpha1-arm64-v8a.apk \
    --new-apk releases/v3.0.0-alpha2/Gaku-v3.0.0-alpha2-arm64-v8a.apk \
    --out-patch dist/Gaku-v3.0.0-alpha2-from-v3.0.0-alpha1-arm64-v8a.patch
```

### Batch Directory Mode:
```bash
python3 tools/make_delta_patch.py \
    --old-dir releases/v3.0.0-alpha1/ \
    --new-dir releases/v3.0.0-alpha2/ \
    --out-dir dist/ \
    --tag v3.0.0-alpha2
```

This generates:
- Individual `.patch` files for each ABI and flavor.
- `update-manifest.json` containing version codes, download URLs, file sizes, and SHA-256 hashes.
- `SHA256SUMS.txt` for checksum verification.

### Publishing to GitHub Releases:
```bash
gh release create v3.0.0-alpha2 \
    dist/Gaku-v3.0.0-alpha2-*.apk \
    dist/*.patch \
    dist/update-manifest.json \
    dist/SHA256SUMS.txt \
    --title "Gaku v3.0.0-alpha2" \
    --notes-file RELEASE_NOTES.md
```
