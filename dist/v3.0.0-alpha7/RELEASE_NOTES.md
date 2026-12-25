# Gaku v3.0.0-alpha7: Robust Updater, Multi-Hop Chained Deltas & Custom Patch Engine

## What's New

### 1. Robust Updater Architecture (Zero Fragile Regexes)
- Completely replaced legacy regex parsing of GitHub Release JSON payloads with a balanced bracket-depth character scanner (`splitTopLevelJsonObjects`) and native Android `JSONObject` / `JSONArray` parsing.
- Resolves the issue in `alpha5` where nested `uploader` / `reactions` objects in GitHub's API responses truncated release payloads at ~3,149 characters and prevented delta patch detection.
- Added strict contract tests (`UpdateManagerApiContractTest`) to guarantee that complex nested API payloads parse reliably without truncation.

### 2. Multi-Hop Chained Delta Patching
- Implemented a Breadth-First Search (BFS) graph pathfinder in `UpdateManager` that finds the shortest chain of delta patches across intermediate versions (e.g., `alpha4 -> alpha5 -> alpha6 -> alpha7`).
- Sequentially downloads each intermediate patch, verifies patch SHA-256 hashes, applies `BspatchEngine` reconstructions, validates intermediate APK checksums, and produces the verified target APK.
- Users who skip releases can now update using tiny delta patches (~500 KB per hop) instead of downloading a 60–90 MB full APK.

### 3. Developer & Diagnostics: Apply Custom Delta Patch
- Added a new **Developer & Diagnostics** category under Settings with **"Apply Custom Delta Patch"**.
- Allows users to select any `.patch` file directly from device storage using the system file picker.
- Gaku verifies the `BSDIFF40` magic header, applies the patch to `/data/app/.../base.apk` via the on-device `BspatchEngine`, verifies checksums, and invokes the Android Package Installer.

### 4. Standalone CLI Patching Tools for Commandline / Termux Users
- Attached standalone patching utilities directly to this GitHub release:
  - `bspatch-aarch64`: A completely self-contained, statically linked 64-bit ARM binary (runs on Android/Termux without needing `apt`, `pkg`, or dynamic libraries).
  - `bspatch.py`: A lightweight (~2 KB) zero-dependency Python 3 script using standard library `bz2` to apply BSDIFF40 patches on any system with Python.

### 5. Multi-Baseline Delta Patches
- Automated CI now downloads multiple preceding releases (e.g. both `alpha6` and `alpha5`) and generates direct single-hop delta patches from each baseline up to `alpha7`.

---

## Downloads & Verification
All builds are permanently signed with `release.jks`. Verify SHA-256 checksums in `SHA256SUMS.txt`.
