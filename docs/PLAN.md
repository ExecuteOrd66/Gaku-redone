# Gaku Next — Implementation Plan (draft v1)

Rewrite of the Gaku/Kaku Android floating-overlay Japanese OCR reader into a new private repo, implementing
the full spec (overlay capture, OCR, parsing, dictionary, pitch accent, SRS: Jiten/JPDB/Anki) with a better architecture.

## Hard requirements
- minSdk 28 (Android 9) → targetSdk/compileSdk 36. Must work on all Android 9–16 devices.
- On-device ML inference via a modern engine: **LiteRT** (standard build).
- **Huawei build flavor** using **MindSpore Lite** with **Kirin NPU** (HiAI delegate) + CPU fallback.
- Better OCR than ML Kit: **PaddleOCR PP-OCRv6** (small det + small rec; tiny as "fast" option), with **Kanji correction**
  (per-character top-k alternatives with probabilities, like original Kaku's choice window, plus automatic
  dictionary-guided correction).
- Deliverable: signed release APK(s), functionally tested on emulator (API 28 and API 35). No unit tests.

## Build & modules (Gradle KTS, version catalog, AGP 8.x, Kotlin 2.x, JDK 17, coroutines)
- `:app` — Activities (Main, Settings, Onboarding/permissions, Passthrough PROCESS_TEXT/SEND, History/Review list),
  `CaptureService` (foreground, mediaProjection), overlay windows, manual DI (`AppGraph`).
  Product flavors on dimension `engine`: `standard` (LiteRT) and `huawei` (MindSpore Lite, arm64-only ABI split).
- `:core:model` — pure Kotlin data types (OcrChar with candidates, OcrLine, OcrResult, ParsedWord, WordStatus, etc.).
- `:core:ocr` — OCR pipeline independent of runtime: preprocessing, DB post-processing (bitmap → contours → boxes,
  unclip), line ordering (horizontal / vertical / manga RTL), rec batching, CTC decoding with per-char top-k,
  `KanjiCorrector`. Depends on `InferenceBackend` interface (`run(inputs: FloatBuffer, shape): FloatArray`).
- `:core:ocr-litert` — `LiteRtBackend` (com.google.ai.edge.litert, CPU XNNPACK 4 threads, optional GPU delegate).
- `:core:ocr-mindspore` — `MindSporeBackend` (mindspore-lite 2.6 AAR, NPU device → CPU fallback). Only in huawei flavor.
- `:core:dictionary` — prebuilt SQLite (built by `tools/build_dict.py` from JMdict_e + KANJIDIC2 + Kanjium pitch accents),
  indexed lookup tables (`entry`, `kanji_form`, `reading_form`, `pitch`, `kanji_info`), Deinflector (ported), Kuromoji
  tokenizer, `LocalSentenceParser`, `DictionaryLookup` (longest-match + deinflection, ranking).
- `:core:srs` — Retrofit/OkHttp clients (single cached instance, auth interceptor, no BODY logging in release):
  `JitenClient`, `JpdbClient`, `AnkiConnectClient`, `AnkiDroidClient` (AnkiDroid AddContentApi, on-device);
  `SentenceParser` impls (Jiten, JPDB, Local), `ReviewRepository` (mine / grade / blacklist / never-forget /
  status changes persisted in local `user_words` DB + remote).

## OCR pipeline (Kotlin, runs on Dispatchers.Default; one engine instance, Mutex-guarded)
1. Crop ROI from screen capture (ImageReader → Bitmap with rowPadding handled; reuse buffers).
2. Det: resize long side to 960 (fixed 960x960 letterboxed tensor in TFLite — fixed shapes), normalize ImageNet mean/std,
   BGR. Output prob map → threshold 0.3 → connected components → min-area rects (rotating calipers on convex hull) →
   box score ≥ 0.6 → unclip ratio 1.5–2.0 → map back to crop coordinates.
3. Orientation: per box, vertical if h/w ≥ 1.5 (or user setting forces H/V). Vertical crops rotated 90° CCW before rec.
4. Rec: height 48, fixed widths {320, 640, 1280} buckets (3 TFLite rec models? or one width 960 with padding and line
   chunking). CTC softmax output [T, C]. Decode greedily; for each emitted char keep top-5 (char, prob) at its peak
   timestep, plus x-range in crop → per-character bounding boxes (needed for word hitboxes and the correction UI).
5. Line ordering: vertical → columns right-to-left; horizontal → top-to-bottom; manga block grouping.
6. KanjiCorrector:
   - Rule fixes (from Kaku OcrCorrection: `<`→く, `ー` vs `一` by neighbor script, `口`/`ロ`, `力`/`カ`, `夕`/`タ`, `二`/`ニ`,
     `工`/`エ`, `八`/`ハ`, `卜`/`ト`, half/fullwidth normalization).
   - Confusion sets merged into candidate lists (static lookalike table).
   - Dictionary-guided beam search over low-confidence positions (prob < 0.85): score = Σlog p_ocr + λ·(dictionary
     coverage of longest-matching words) ; pick best; record original + alternatives.
   - Manual: in overlay, long-press a word/char → Kanji choice popup showing top-k candidates with % confidence;
     tap to replace, or "edit" to type; re-parse affected line.

## Overlay & service (fixes every bug listed in the spec's §10)
- `CaptureService`: FGS type mediaProjection; Android 14+ new consent per session (no token reuse), started before
  `getMediaProjection`; handles `onCapturedContentResize/VisibilityChanged` (API 34), single-app capture, rotation
  (recreate VirtualDisplay+ImageReader), screen-off → pause. POST_NOTIFICATIONS request on 33+. Immutable PendingIntents,
  non-exported receivers via explicit intents.
- Notification actions: Hide/Show, Instant mode, Text direction (Auto/H/V), Stop.
- `CaptureWindow` (ROI box): drag, resize handle, long-press → preset bar (Line/Para/Sub/Bubble), snap guides
  (magnetic alignment actually wired), double-tap → OCR, 3-finger tap → stop, instant mode (auto-OCR after move settles).
  Hides itself (alpha 0 / gone) for the capture frame so the border isn't in the screenshot.
- `WordOverlayView`: underline (H) / side-line (V) colored by status; hit-testing per word; correct UTF-16/codepoint
  alignment between parser tokens and OCR char boxes (sequential search alignment, not index drift).
- `WordDetailWindow`: smart placement (largest gap), header (word, reading/furigana), status badge, mora-aware pitch
  accent graph, numbered senses + POS, conjugation/deinflection reason, kanji breakdown (KANJIDIC2), buttons:
  Mining (Add / Blacklist / Never forget) or Grading (Nothing/Something/Hard/Good/Easy) → updates local status &
  overlay immediately. "Send to Anki" (AnkiDroid or AnkiConnect), copy, open in Jiten/JPDB.
- `KanjiChoiceWindow` (candidates) + `EditWindow` (manual edit with zoomed char crop).
- History of OCR results (Room-less SQLite or simple table) in app.

## Parsing backends
- `offline` (default; no account needed): Kuromoji tokens → dictionary lookup w/ deinflection → ranking.
- `jiten`: POST /api/reader/parse; vocabulary details batched/parallel with coroutines + LRU + disk cache.
- `jpdb`: POST /api/v1/parse with UTF-8 byte offsets → codepoint offsets; deck selection (list-user-decks) for mining;
  add/remove vocabulary (blacklist / never-forget); review grading.
- Failures in remote backends fall back to offline parser with a toast.

## Settings (PreferenceFragmentCompat)
OCR engine/model tier (small/tiny), backend (Kirin NPU/CPU or LiteRT CPU/GPU), text direction, auto-correction
on/off + threshold, overlay appearance (border color/thickness, snap, preset bar), parser backend + API keys
(stored in EncryptedSharedPreferences), JPDB deck, young threshold, AnkiConnect URL/deck, AnkiDroid deck/model,
dictionary re-init, clear user data.

## Model tooling (`tools/`)
- `convert_models.py`: download PP-OCRv6 ONNX (small/tiny det+rec) → onnxsim → fixed shapes → onnx2tf → FP16/FP32
  `.tflite`; extract `character_dict` from inference.yml → `ppocrv6_dict.txt`; verify TFLite vs ONNX outputs on sample
  images.
- `convert_mindspore.ps1`: `converter_lite --fmk=ONNX` (fixed `--inputShape`) → `.ms` for huawei flavor.
- `build_dict.py`: JMdict_e + KANJIDIC2 + Kanjium accents → `gaku_dict.db` (compressed asset, copied on first run).

## Testing
- Emulators: API 28 (default x86_64) and API 35 (google_apis x86_64; can run arm64 huawei build via ARM translation
  for CPU path). Functional test via adb: install, grant overlay (appops), start capture (UI automator to accept
  projection dialog), display sample Japanese images (horizontal & vertical) in a viewer app, double-tap ROI, screenshot,
  verify OCR text + popup + correction UI. Desktop-side check: run TFLite models via Python on sample images.

## Out of scope / deferred
- On-device VLM mode (PaddleOCR-VL-1.6 via LiteRT-LM, ~1 GB, flagship only) — documented as future option.
- Play Store publishing.

---

# v2 — Revisions after critique (GPT-6.2 Sol, low) — AGREED PLAN

Model choice confirmed by research (Sonnet 5.5): **PP-OCRv6 small det + small rec** (CTC head → per-timestep softmax →
per-character top-k). Tiny tier optional later. VLM (PaddleOCR-VL via LiteRT-LM) stays deferred (≈1 GB, flagship only).

Milestones (in order; each gated on the previous one working):
- **M0 Model qualification.** Pin ONNX revisions + converter env (onnx2tf, TF 2.19) + runtime (LiteRT 1.x, MindSpore
  Lite 2.6.0). Batch 1, one fixed shape per model, FP32 first. Compare ONNX vs TFLite on identical tensors (drift,
  decoded text, candidate order). Reject Flex/custom ops. Then convert ONNX → `.ms` with converter_lite.
  Backend contract exposes input/output shapes, layout (NHWC/NCHW) and whether output is already softmaxed.
- **M1 Vertical slice (offline).** Signed release APK: onboarding → consent → ROI → OCR → offline parse/lookup →
  word popup → candidate replacement → reparse; verified on API 28 + 35 emulators (+ API 36 for Android 16).
- **M2** Pitch accent, kanji info, history, diagnostics view (raw OCR, backend actually used, stage timings).
- **M3** Remote providers one at a time (Jiten → JPDB → AnkiConnect / AnkiDroid) with explicit success/failure states.
- **M4** Polish: presets, snap guides, instant mode, notification toggles, auto dictionary-guided correction,
  manga block ordering, tiny/GPU options.

Specific changes:
- Det defaults from reference config: `thresh=0.2, box_thresh=0.45, unclip_ratio=1.4`, resize keeping aspect then pad
  to multiple of 32 inside a fixed tensor; validate against ONNX reference.
- Verify rec class count vs dictionary (blank=0, space last), and whether output is already softmax.
- Vertical text: build small Japanese fixtures (horizontal, vertical, mixed). Compare (a) rotate column 90° vs
  (b) **reflow**: split column into ~square glyph cells (projection-profile gaps, width≈height) and lay them out
  horizontally upright. Ship the better one; keep manual H/V override.
- Candidate scores from each aligned CTC emission span (max over span), repeated chars split by blanks preserved,
  hitboxes marked approximate. Model candidates vs lookalike-table candidates visually distinct. Manual edit +
  "restore original" before any automatic correction.
- Overlays: tight touchable windows only (no full-screen touch interceptors); detail popup = its own sized window;
  tapping outside handled with FLAG_WATCH_OUTSIDE_TOUCH. Hide capture chrome and wait for a fresh frame
  (timestamp after hide) before cropping.
- MediaProjection: consent from visible Activity → start FGS (type mediaProjection) → startForeground →
  getMediaProjection → registerCallback → one VirtualDisplay. On rotation/resize: `virtualDisplay.resize()` +
  `setSurface(newImageReader)` (never recreate within a session on 34+). onStop → release everything, require
  fresh consent. Handle single-app capture (API 34+) via onCapturedContentResize/visibility; ROI mapping uses the
  capture size.
- Huawei flavor: arm64-v8a only; MindSporeBackend tries NPU (KirinNPU device + CPU fallback device in same context),
  rebuilds as CPU-only on init/inference failure; reports actual device in diagnostics. **Kirin NPU execution
  cannot be verified without Huawei hardware — reported as a gap.** ARM64 CPU path tested on emulator only if the
  x86_64 image's ARM translation works.
