## Gaku-redone v3.0.0-alpha5 — Permanent Release Signing, Prerelease Channels & Accelerated CI

> [!IMPORTANT]
> **Fresh Install Required Once**: Because `v3.0.0-alpha3` and `v3.0.0-alpha4` were signed with ephemeral throwaway debug keys generated on temporary GitHub Actions runners, updating over them fails with Android's "App not installed" signature mismatch. 
> Starting with **v3.0.0-alpha5**, all releases are signed with a **permanent, persistent release keystore**. Please uninstall your existing Gaku build once and install `v3.0.0-alpha5`. **All future updates (in-app delta patches, full APKs, and Obtainium) will update seamlessly in-place without ever requiring an uninstall.**

---

### 📱 Obtainium 1-Tap Installation
Users tracking updates via [Obtainium](https://obtainium.imranr.dev/) can add Gaku-redone directly:
```text
obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone
```
Standardized APK naming (`Gaku-v3.0.0-alpha5-{abi}.apk`) ensures Obtainium matches the exact architecture for your device.

---

### ✨ Major Changes in Alpha 5

#### 1. 🔑 Permanent Release Signing Key (`release.jks`)
- Enforced a permanent, project-level release signing key for all GitHub Actions and local builds.
- Added explicit **V1 (JAR), V2 (Full APK), and V3 (Key Rotation)** signature scheme support.
- Resolves Android package manager signature rejection (`INSTALL_FAILED_UPDATE_INCOMPATIBLE` / "App not installed") for all subsequent delta and full updates.

#### 2. 📡 In-App Pre-Release & Nightly Channel Following
- Added `include_prereleases` toggle in Settings under **Updates & About** (defaults to enabled for alpha/beta/nightly users).
- Rewrote `UpdateManager` to query GitHub's release feed with support for pre-releases, alphas, betas, and nightlies.
- Enhanced semantic version progression engine to intelligently rank alpha/beta builds (e.g. `alpha5 > alpha4`) and timestamped nightly tags (`nightly-YYYYMMDD`).
- Normalized version matching in `tools/make_delta_patch.py` so delta patches seamlessly match installed version strings.

#### 3. ⚡ High-Speed CI Release Pipeline
- Re-architected release workflow into concurrent matrix runners (`standard` and `huawei` build in parallel).
- Integrated `gradle/actions/setup-gradle@v4` with official Gradle task build caching.
- Bypassed redundant release `lintVital` static analysis during APK assembly, cutting release build time from 14 minutes down to under 4 minutes.

---

### 🕹️ Features Carried Over from Alpha 4
- **Virtual Joycon / Thumb Scroll Wheel**: Transparent controller docked on thumb-accessible edge for landscape visual novel reading (vertical line stepping, horizontal word navigation with luminous focus glow, center-tap instant lookup).
- **Safe Furigana Alignment**: Physical boundary clamping prevents ruby text from ever painting over kanji characters.
- **Active Line Furigana Focus**: Furigana renders selectively on the active line in multi-line captures, eliminating ruby clutter.
- **Configurable Furigana Font Size**: New `furigana_scale_pct` slider in Preferences (30% to 60%, default 50%).
- **Ergonomic 10% / 80% / 10% Popup**: 10% sticky header, 80% scrollable definitions (`layout_weight = 1f`), and 10% sticky footer.
- **Experimental Pitch Accent Recoloring**: Setting exposed in Advanced OCR Preferences.
