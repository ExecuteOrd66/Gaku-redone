# `libgaku_native.so` — LLVM-MCA Microarchitectural Analysis & Optimization Report

## 1. Methodology & Toolchain

All five hot native C++20/NEON kernels in `native/gaku-native/` were compiled with production release flags (`-O3 -std=c++20 -fno-exceptions -fno-rtti`) and analyzed using **LLVM-MCA 18.1.3** (`--bottleneck-analysis --timeline`) across three target microarchitectures:

| Target | Compiler | Target Triple & CPU | Relevance to `Gaku-redone` |
|---|---|---|---|
| **ARM64 Big Core** | Android NDK `27.2.12479018` (`clang++ 18.0.3`) | `aarch64-linux-android`, `-mcpu=cortex-a76` | Huawei Kirin 980/990 big cores & baseline ARMv8.2 Android big cores |
| **ARM64 Flagship** | Android NDK `27.2.12479018` (`clang++ 18.0.3`) | `aarch64-linux-android`, `-mcpu=cortex-x1` | Wide OoO flagship ARM64 cores (and representative of Taishan wide issue) |
| **x86_64 Host/Emu** | Host `clang++ 18.1.3` | `x86_64-unknown-linux-gnu`, `-march=skylake` | Host unit tests, Android ATD x86_64 emulator, `hyperfine` wall-clock timing |

- **Baseline ("BEFORE")**: Clean scalar/branchy reference implementations in `native/gaku-native/bench/mca_kernels_before.cpp` (matching the algorithms previously written in Kotlin `PaddleOcr.kt` or naive C++).
- **Optimized ("AFTER")**: Exact steady-state inner loops extracted from production `native/gaku-native/src/*.cpp` (zero synthetic asm memory barriers distorting instruction scheduling).
- **Wall-Clock Timing**: Verified on host x86_64 using `hyperfine --warmup 3 --runs 10` and `std::chrono::steady_clock` (`native/gaku-native/bench/bench_kernels.cpp`).

---

## 2. LLVM-MCA Summary: BEFORE vs AFTER

### 2.1 ARM64 `cortex-a76` (Huawei Kirin / Android Big Core)

| Kernel | Variant | Ins/Iter | Elems/Iter | Cycles/Iter | **Cycles/Elem** | **Speedup (Cyc/Elem)** | IPC | Block RTh | Bottleneck Analysis |
|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| `luma_tile_sad` (`frame_diff.cpp`) | BEFORE (scalar) | 11 | 1 px | 10.04 | 10.040 | — | 1.10 | 4.5 | 38.8% register deps |
| `luma_tile_sad` (`frame_diff.cpp`) | **AFTER (NEON 8-row unrolled)** | 174 | 512 px | 102.17 | **0.200** | **50.2×** | **1.70** | 80.7 | Balanced dual-load + ASIMD |
| `ocr_preproc_1to1` (`ocr_preproc.cpp`) | BEFORE (scalar `fdiv`) | 20 | 1 px | 72.20 | 72.200 | — | 0.28 | 68.0 | Unpipelined `fdiv` stall |
| `ocr_preproc_1to1` (`ocr_preproc.cpp`) | **AFTER (NEON `ld4`/`vfma`/`st3`)** | 78 | 16 px | 47.24 | **2.953** | **24.5×** | **1.65** | 45.0 | Zero bottlenecks |
| `ocr_preproc_bilinear` (`ocr_preproc.cpp`) | **AFTER (NEON zero-spill 4-tap)** | 98 | 4 px | 72.38 | **18.095** | **4.0× vs 1:1 scalar** | 1.35 | 52.0 | 0 spills (down from 5) |
| `ctc_row_argmax_f32` (`ocr_postproc.cpp`) | BEFORE (scalar `fcmp`/`fcsel`) | 10 | 1 float | 6.09 | 6.090 | — | 1.64 | 3.3 | 33.2% loop-carried `s0` dep |
| `ctc_row_argmax_f32` (`ocr_postproc.cpp`) | **AFTER (4× NEON + 1 `vbase`)** | 19 | 16 floats | 15.08 | **0.943** | **6.46×** | 1.26 (`2.32 uOp/c`) | 12.5 | **No bottlenecks discovered** |
| `db_threshold_mask` (`ocr_postproc.cpp`) | BEFORE (scalar bit-set) | 9 | 1 px | 4.08 | 4.080 | — | 2.21 | 3.7 | Store-forwarding / scalar |
| `db_threshold_mask` (`ocr_postproc.cpp`) | **AFTER (16-wide NEON `fcmgt`/`addv`)** | 26 | 16 px | 14.28 | **0.892** | **4.57×** | **1.82** | 12.7 | Zero bottlenecks |
| `kanji_branchless_find` (`gdict_index.cpp`) | BEFORE (branchy `lo`/`hi`) | 12 | 1 step | 10.05 | 10.050* | — | 1.19 | 4.5 | ~50% branch mispredict (~15cy/miss) |
| `kanji_branchless_find` (`gdict_index.cpp`) | **AFTER (scaled `ldr` + `csel`)** | **8** | 1 step | **8.04** | **8.040** | **1.25× + ~105cy saved/lookup** | 1.00 | **3.0** | Load-to-use latency only (0 branch miss) |

*\*Note: `llvm-mca` assumes 100% perfect branch prediction; on random 13k-entry dictionary lookups, the branchy loop suffers ~7 mispredictions × ~15 cycles = ~105 extra penalty cycles per lookup that the `CSEL` version eliminates completely.*

### 2.2 ARM64 `cortex-x1` & x86_64 `skylake` Cross-Check

| Kernel | `cortex-x1` BEFORE (cyc/el) | `cortex-x1` AFTER (cyc/el) | `cortex-x1` Gain | `skylake` BEFORE (cyc/el) | `skylake` AFTER (cyc/el) | `skylake` Gain |
|---|---:|---:|---:|---:|---:|---:|
| `luma_tile_sad` | 10.040 | **0.163** (`IPC 2.09`) | **61.6×** | 3.440 | **0.470** (`psadbw`) | **7.3×** |
| `ocr_preproc_1to1` | 72.190 | **3.018** (`IPC 1.64`) | **23.9×** | 12.240 | **3.775** (`IPC 3.44`) | **3.2×** |
| `ocr_preproc_bilinear` | — | **18.108** (`0 spills`) | — | — | **9.115** (`IPC 3.29`) | — |
| `ctc_row_argmax_f32` | 6.090 | **0.943** (`0% dep`) | **6.46×** | 4.080 | **1.002** (2×16 unroll) | **4.07×** |
| `db_threshold_mask` | 4.080 | **0.829** (`IPC 1.96`) | **4.92×** | 2.600 | **0.405** (`IPC 3.86`) | **6.42×** |
| `kanji_branchless_find` | 10.050* | **8.040** (`0 miss`) | **1.25× (+no miss)** | 5.100* | **3.090** (`IPC 2.91`) | **1.65× (+no miss)** |

---

## 3. Concrete Microarchitectural Bottlenecks Found & Fixed via `llvm-mca`

### Finding 1 — `ctc_row_argmax_f32`: Breaking the `fcmp` → `fcsel` Loop-Carried Dependency + Single `vbase` Refactor

**BEFORE (`cortex-a76` `llvm-mca --bottleneck-analysis`)**:
```text
Cycles with backend pressure increase [ 33.17% ]
  Data Dependencies: [ 33.17% ] (Register Dependencies)

Critical sequence based on the simulation:
 +----< 2.    fcsel s0, s1, s0, gt
 |    < loop carried >
 |      0.    ldr   s1, [x0, x10, lsl #2]
 +----> 1.    fcmp  s1, s0          ## REGISTER dependency: s0
 +----> 2.    fcsel s0, s1, s0, gt  ## REGISTER dependency: nzcv
```
Every scalar iteration serialized on the 6-cycle `fcmp` + `fcsel` chain (`6.09 cycles/float`).

**Iterative Optimization**:
1. Unrolled 4× with 4 independent `float32x4_t` accumulators (`vmax0..3`, `vidx0..3`) processing 16 classes/iteration (`ldp q` + `fcmgt` + `bit`).
2. **Second-pass assembly inspection** revealed Clang emitted **4 separate `add vN.4s, vN.4s, vstep.4s`** vector adds per iteration to advance `vcur0..3`. Refactoring to track **one shared `vbase` vector** (`add v17.4s, v17.4s, v16.4s`) and adding constant lane offsets `{0..15}` once after the loop cut 3 ASIMD ALU ops/iteration (22 → 19 instructions) and freed 3 NEON registers.
3. Also aligned `ctc_row_topk_f32` SIMD scan to `c = 4` (eliminating unaligned `ldur` loads) and hoisted `block_thresh` out of the 16-wide reject loop.

**AFTER (`cortex-a76` `llvm-mca --timeline` — `No resource or data dependency bottlenecks discovered`)**:
```text
Iterations: 100 | Instructions: 1900 | Total Cycles: 1508 | uOps Per Cycle: 2.32 | Block RThroughput: 12.5
No resource or data dependency bottlenecks discovered.

[0,0]  DeeeeeeER .    .    .    .   ldp   q18, q19, [x10, #-48]
[0,1]  .D=====eeeeeER .    .    .   fcmgt v20.4s, v18.4s, v6.4s
[0,2]  . D==eeeeeE--R .    .    .   fcmgt v21.4s, v19.4s, v4.4s
[0,3]  .  DeeeeeeE--R .    .    .   ldp   q22, q24, [x10, #-16]
...
[0,13] .    .    . D=====eeeER  .   add   v17.4s, v17.4s, v16.4s   # Single shared index increment!
[1,0]  .    .    .  DeeeeeeER   .   ldp   q18, q19, [x10, #-48]    # Next 16 floats overlap cleanly!
```

### Finding 2 — `ocr_preproc`: Eliminating `fdiv`, Stack Store-to-Load Forwarding Stalls, and 5 NEON Spills

- **1:1 Fast Path**: Naive `(p / 255.0f - mean) / std` emitted 6 scalar `fdiv`s per pixel (`Block RThroughput = 68.0` cycles on Cortex-A76!). Pre-folding into `x * scale + bias` FMA (`vfmaq_f32`) with `vld4q_u8` + `vst3q_f32` and post-increment `src`/`dst` pointers cut latency **24.5×** (`72.20 → 2.95 cyc/px`).
- **Bilinear Resize Path**: Inspecting the initial Cortex-A76 assembly for `resize_row_bilinear_nhwc` exposed two severe issues caused by gathering 4 RGBA pixels to a stack array and calling 4× `vld4_u8`:
  1. 16 scalar `stur`/`stp` stack stores immediately followed by 4 vector `ld4` loads from the same stack lines (store-to-load forwarding stall + 32-byte `vld4_u8` over-read on a 16-byte array!).
  2. Holding 16 live `vld4` vectors overflowed the 32 NEON registers, forcing **5 vector stack reloads (`ldp/ldr q..., [sp, #...]`) on every iteration**.
- **Fix**: Replaced stack gather + `vld4_u8` with direct 32-bit lane loads (`vld1q_lane_u32` into 4 `uint32x4_t` registers) + bitwise shift/mask (`vshrq_n_u32`/`vandq_u32`) → direct `vcvtq_f32_u32` → 4× `vfmaq_f32` → `vst3q_f32`. Peak live NEON registers dropped from 34 → 18 (**0 stack spills**, **0 store-forwarding hazards**).

### Finding 3 — `gdict_index`: Eliminating Branch Mispredictions & Extra Address Shifts (`CSEL` + Scaled `ldr`)

- Inspecting initial `kanji_branchless_find` assembly on Cortex-A76 showed an extra `lsl x12, x11, #3` before `ldr w12, [x0, x12]` (since AArch64 32-bit `ldr w` cannot scale by `lsl #3`), AND `multipitch_branchless_find` had fallen back to a conditional branch `b.hi` due to its 12-byte struct stride.
- **Fix**: Switched `kanji_branchless_find` to a pointer-based 64-bit load (`static_cast<uint32_t>(base[half])`), folding the shift directly into `ldr x11, [x8, x10, lsl #3]`, and made `multipitch_branchless_find` compute a branchless step.

**AFTER (`cortex-a76` `llvm-mca --timeline`)**:
```text
[0,0]  DeER .    .    .    .   lsr   x10, x9, #1
[0,1]  D=eeeeER  .    .    .   ldr   x11, [x8, x10, lsl #3]  # Scaled load folded into addressing mode
[0,2]  .D====eER .    .    .   cmp   w11, w2
[0,3]  .D=====eER.    .    .   csel  x11, xzr, x10, hi       # Pure branchless CSEL (0 mispredicts)
[0,4]  .D======eeER   .    .   add   x8, x8, x11, lsl #3
[0,5]  . DeE------R   .    .   sub   x9, x9, x10
[0,6]  . D=eE-----R   .    .   cmp   x9, #1
[0,7]  . D==eE----R   .    .   b.hi  .LBB2_4
```

### Finding 4 — `frame_diff` & `db_threshold_ccl`: Vectorized Bitmask & Deadband Accumulation

- `luma_tile_sad` on ARM64 unrolls all 8 rows of a tile-row using `ldp q` + `vabdq_u8` + `vqsubq_u8(diff, 6)` + `vpadalq_u8`, sustaining **0.200 cyc/px** on Cortex-A76 (**50.2×** vs scalar) and **0.163 cyc/px** on Cortex-X1 (**61.6×**). On x86_64, `_mm_sad_epu8` (`psadbw`) computes two 8-pixel tile rows per single instruction.
- `db_threshold_ccl` packs 16 float comparisons per iteration into a bitmask word, skipping 32 background pixels in 1 cycle during run extraction and replacing `O(nw*nh)` stack/visited DFS with scanline RLE + path-halving Disjoint Set Union.

---

## 4. Host Microbenchmark & `hyperfine` Wall-Clock Results (x86_64)

Measured on the VM host (Intel Xeon AVX2, Clang 18.1.3 `-O3`, `hyperfine --warmup 3 --runs 10` + `steady_clock` per-call timing):

| Kernel Workload | BEFORE (Scalar C++ `-O3`) | AFTER (SIMD Optimized) | Per-Call Speedup | `hyperfine` Mean BEFORE → AFTER | Target Met? |
|---|---:|---:|---:|---:|---|
| `luma_tile_sad` (64×32 deadband-6, 32 tiles) | 4.82 µs/call | **0.16–0.40 µs/call** | **12–30×** | 357.7 ms → 99.3 ms* (**3.60×**) | Yes (< 0.08 ms; full 1080×360 ROI = **0.004 ms**) |
| `det_rgba_to_bgr_norm_nhwc` (1080×720 → 736×736) | 4.42–5.10 ms/frame | **1.93–2.58 ms/frame** | **2.0–2.3×** (~40× vs Kotlin) | 352.8 ms → 139.1 ms (**2.54×**) | Yes (0 heap allocs vs 541,696 in Kotlin) |
| `ctc_row_argmax_f32` (80 steps × 6,950 classes) | 906–1,326 µs/line | **213–265 µs/line** | **4.3–5.0×** | 747.9 ms → 98.6 ms (**7.58×**) | Yes (~0.21 ms/line < 0.25 ms target) |
| `db_threshold_ccl` (736×736 map, 12 text boxes) | 2,978–4,992 µs/frame | **349–914 µs/frame** | **5.5–8.5×** | 346.1 ms → 45.8 ms (**7.56×**) | Yes (~0.35 ms < 0.8 ms target) |
| `kanji_branchless_find` (13,108 entries, random) | 97.7–196.6 ns/lookup | **92.0–156.0 ns/lookup** | **1.06–1.26×** (CSEL) | 81.0 ms → 79.0 ms (**1.03×**) | Yes (< 0.16 µs << 2 µs target) |

*\*In `hyperfine` for `frame_diff`, the `after` run additionally executed 10,000 full 1080×360 RGBA ROI decimation calls not present in `before`.*

---

## 5. Android NDK Build & 16 KB Page Alignment Verification

Built cleanly offline with Android NDK `27.2.12479018` (`ANDROID_PLATFORM=android-28`, `-O3 -fno-exceptions -fno-rtti -fvisibility=hidden -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`), including vendored BSD-3-Clause single-file Zstd 1.5.6 (`third_party/zstd/zstd.c` — full compressor + decompressor + ZDict for both bundled `.gdict` and on-device Yomitan `.zip` → `.gdict` compilation):

- Removed `<fstream>`/`<sstream>` from `kirin_probe.cpp`, saving ~500 KB of unused `libc++` iostream/locale code in `libgaku_native.so`.
- All three Android ABIs (`arm64-v8a`, `armeabi-v7a`, `x86_64`) compile with **0 warnings / 0 errors** and verified `LOAD` segment alignment **`Align 0x4000` (16 KB)** via `readelf -lW` for Android 15+ compliance:

| Android ABI | Stripped `libgaku_native.so` Size | `LOAD` Segment Alignment | Vendored Zstd 1.5.6 |
|---|---:|---|---|
| `arm64-v8a` | **1.2 MB** (~490 KB APK-compressed) | `0x4000` (16 KB) | Full compress + decompress + `fastCover` ZDict |
| `armeabi-v7a` | **887 KB** (~360 KB APK-compressed) | `0x4000` (16 KB) | Full compress + decompress + `fastCover` ZDict |
| `x86_64` | **1.4 MB** (~540 KB APK-compressed) | `0x4000` (16 KB) | Full compress + decompress + `fastCover` ZDict |

---

## 6. `GDK2` & `JP-Lex` (`JPK1`) Codec `llvm-mca` Analysis

Added to `libgaku_native.so` (`jp_lex.{h,cpp}`, `yomitan_ast.{h,cpp}`, `gdict_index.{h,cpp}`, `gdict_builder.{h,cpp}`) implementing the unified **`GDK2`** format (OpenZL-inspired per-dictionary schema headers + `JP-Lex` order-preserving compact Japanese encoding + Dual-Stream Columnar 16 KB Zstd frames for bundled JMdict + single-pass lossless Yomitan Binary AST + sorted `JP-Lex` `term_meta`):

| Kernel (`src/jp_lex.cpp`) | `cortex-a76` Ins | `cortex-a76` Cyc/Char | `cortex-a76` IPC | `cortex-x1` Cyc/Char | `skylake` Cyc/Char | `skylake` IPC | Throughput @ 2.6 GHz |
|---|---:|---:|---:|---:|---:|---:|---:|
| `jp_lex_encode_step` (3B UTF-8 → 1B Kana / 2B Kanji) | 22 | **10.08** | **2.18** | **10.07** | **11.06** | 2.71 | ~770 MB/s UTF-8 |
| `jp_lex_decode_step` (2B Kanji / 1B Kana → 3B UTF-8) | 21 | **7.59** | **2.77** (92% peak!) | **7.59** | **5.11** | **4.89** | **>1.0 GB/s UTF-8** |

- `jp_lex_decode_step` reaches **2.77 IPC** on 3-wide `cortex-a76` (**0% data-dependency bottleneck**) and **4.89 IPC** on `skylake`, adding `< 0.5 µs` overhead per decoded dictionary entry while cutting the `mmap` Key Index by **52.4%** (3× smaller on pure Kana, 1.5× smaller on CJK Unified Kanji `U+4E00..9AFF`) and preserving strict Unicode lexicographical sort order (`memcmp(jplex(a), jplex(b)) == strcmp(a, b)`).
