# Gaku-redone PP-OCRv6 LiteRT 2.5.0 Model Optimizer

Reproducible FlatBuffer optimization, Japanese CTC head pruning, and strict CER non-regression verification suite for `PP-OCRv6` on **LiteRT 2.5.0** (GMS-free, zero Flex ops, Huawei Kirin compatible).

## Scripts

- `prune_charset.py` — Builds a deterministic strict Japanese charset (`ppocrv6_dict_jp.txt`, **7,730 lines / 7,732 classes** vs 18,708 / 18,710 original) taking the exact union of 100% JIS X 0208 L1+L2, 100% CP932/Shift_JIS, 100% JMdict characters from `gaku_dict.db`, 100% `Lookalikes.kt` entries, JP core punctuation/kana/symbols, and Latin-extended sink guards. Surgically slices the final `FULLY_CONNECTED` weight `[18710, 120] -> [7732, 120]` and bias `[18710] -> [7732]` before `SOFTMAX` directly in the `.tflite` FlatBuffer.
- `quantize_tflite.py` — Zero-Flex-op FlatBuffer weight optimizer supporting:
  - `fp16`: Packs FP32 weights into `FLOAT16` + `DEQUANTIZE` (exact 2× shrinkage, 100% native XNNPACK FP16 & ML Drift GPU `FP16_WITH_FP32_ACCUM`).
  - `w8a32_drq`: True native TFLite Dynamic-Range Quantization (per-channel symmetric `INT8` on `CONV_2D` + `FULLY_CONNECTED`, direct `FLOAT32` biases, `asymmetricQuantizeInputs=True`, sensitive `DEPTHWISE_CONV_2D` & `TRANSPOSE_CONV` preserved in FP16) with 100% XNNPACK delegation and zero graph fragmentation.
- `generate_fixtures.py` — Stages the 4 official `gaku-next` sample fixtures plus 28 synthetic Japanese screen renders (horizontal, vertical manga/novel, 12–16px dense kanji, dark VN boxes, outlined JRPG gradients, JPEG q=35, blur, low-contrast, rare JMdict kanji).
- `benchmark_verify.py` — Real `ai-edge-litert==2.5.0` end-to-end OCR evaluation harness measuring file size, SHA-256, Flex-op count, XNNPACK delegation, detector probability max-abs-diff, box recall & mean IoU, Levenshtein CER, exact-match rate, top-5 candidate recall, and latency.
- `build_all_tiers.py` — End-to-end driver generating all candidate variants, enforcing the strict CER non-regression gate (`ΔCER <= 0.1 pp`), staging winning `.tflite` + `dict.txt` files under `out/`, and emitting `out/model_tiers.json` and `out/benchmark_report.json`.

## Reproducing

```bash
python3 tools/ocr_optimizer/build_all_tiers.py
```

Outputs are written to `tools/ocr_optimizer/out/`.
