#!/usr/bin/env python3
"""Surgical JP Charset Head Pruning for PaddleOCR PP-OCRv6_small_rec TFLite models.

Builds a deterministic, strict-non-regression Japanese dictionary from the full
18,708-line PP-OCRv6 dictionary by taking the exact union of:
  - 100% JIS X 0208 Level 1 & Level 2 kanji/symbols
  - 100% CP932 / Shift_JIS characters
  - 100% JMdict dictionary characters (extracted from gaku_dict.db when available)
  - 100% Lookalikes.kt confusable characters
  - 100% JP Core (ASCII, Hiragana, full/half Katakana, JP punctuation, fullwidth, symbols)
  - Common Latin-extended / technical sink characters to prevent OOV softmax spillover

Then surgically slices the final CTC FULLY_CONNECTED head weight [C_full, D] -> [C_jp, D]
and bias [C_full] -> [C_jp] directly in the TFLite FlatBuffer BEFORE the final SOFTMAX,
preserving relative logit ordering among kept classes with zero retraining and zero drift.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sqlite3
from pathlib import Path
from typing import Iterable, List, Sequence, Set, Tuple

import numpy as np
from ai_edge_litert.tools import flatbuffer_utils


# All characters referenced in gaku-next Lookalikes.kt so the corrector never misses an entry.
LOOKALIKE_CHARS: Set[str] = set(
    "あぁおぉいぃりうぅらえぇかがカガヵ力きぎさざくぐ〈<けげこご二ニしじレすず"
    "せぜゼセそぞソただちぢ5つづっッツシてでテとどトド卜ぬめねれわはばぱほぼぽ"
    "ひびぴふぶぷへべぺヘベペまもやゃヤャゆゅユュよょヨョるろルロ口んンソジをヲ"
    "アァマイィ亻ウゥワヮクエェ工オォ才キギ辛クグケタ夕コゴユ口サザ廿スズ又チヂ千"
    "ナ十メノ丿ソハバパ八ヒビピ匕七フブプラヲホボポ木ミ三ム厶リり川ワウクンソシツ"
    "ー一―‐－-丨|、，`ヽ。o○〇0！!Il？?…・·."
    "人入八土士工未末木本朱日曰目白旧己已巳大太犬丈天夫失矢刀力万方千干于午牛"
    "王玉主右石古問間門聞待持特侍時見貝員体休本今令会住往注柱使便更話語詰読続説"
    "借惜措貸資賃問向代伐化宇字守北比鳥烏島候侯壁璧微徴徽綱網鋼崇祟密蜜情清晴精請"
    "専博傅義議儀犠暑署著箸輪論倫輸績積責債険検験剣壊懐瞬隣戦単弾者考老田由甲申電"
    "気汽帰掃場湯陽傷"
)

# Extra common Japanese / manga / VN / bilingual sink characters (Latin accents, units, marks).
SINK_CHARS: Set[str] = set(
    "éèêëàâäçôöùûüñíìîïóòõúáßÉÈÊËÀÂÄÇÔÖÙÛÜÑÍÌÎÏÓÒÕÚÁ"
    "©®™€£¥¢°±×÷µ§¶†‡•·–—‘’“”«»…‰′″"
    "αβγδεζηθικλμνξοπρστυφχψωΑΒΓΔΕΖΗΘΙΚΛΜΝΞΟΠΡΣΤΥΦΧΨΩ"
    "々〆〇ヶヵ゛゜ゝゞヽヾー〜～・"
)


def is_jis_x_0208(ch: str) -> bool:
    if len(ch) != 1:
        return False
    try:
        b = ch.encode("euc_jp")
        return len(b) == 2 and b[0] not in (0x8E, 0x8F)
    except UnicodeEncodeError:
        return False


def is_cp932(ch: str) -> bool:
    if len(ch) != 1:
        return False
    try:
        ch.encode("cp932")
        return True
    except UnicodeEncodeError:
        return False


def is_jp_core(ch: str) -> bool:
    if len(ch) != 1:
        return False
    cp = ord(ch)
    if 0x0020 <= cp <= 0x007E:  # Basic Latin (ASCII)
        return True
    if 0x2000 <= cp <= 0x206F:  # General Punctuation
        return True
    if 0x2100 <= cp <= 0x21FF:  # Letterlike, Number Forms, Arrows
        return True
    if 0x2460 <= cp <= 0x24FF:  # Enclosed Alphanumerics (①②③)
        return True
    if 0x2500 <= cp <= 0x26FF:  # Box Drawing, Geometric Shapes, Misc Symbols (★☆♪♥○●)
        return True
    if 0x3000 <= cp <= 0x30FF:  # CJK Symbols/Punctuation, Hiragana, Katakana
        return True
    if 0x31F0 <= cp <= 0x31FF:  # Katakana Phonetic Extensions
        return True
    if 0x3200 <= cp <= 0x33FF:  # Enclosed CJK Letters/Months, CJK Compatibility
        return True
    if 0xFE10 <= cp <= 0xFE6F:  # Vertical Forms, CJK Compatibility Forms, Small Form Variants
        return True
    if 0xFF00 <= cp <= 0xFFEF:  # Halfwidth and Fullwidth Forms
        return True
    return False


def extract_jmdict_chars(db_path: str | None) -> Set[str]:
    if not db_path or not os.path.exists(db_path):
        return set()
    con = sqlite3.connect(db_path)
    chars: Set[str] = set()
    try:
        for (txt,) in con.execute("SELECT text FROM form").fetchall():
            chars.update(txt)
    finally:
        con.close()
    return chars


def extract_kanjidic_chars(db_path: str | None, freq_or_grade_only: bool = False) -> Set[str]:
    if not db_path or not os.path.exists(db_path):
        return set()
    con = sqlite3.connect(db_path)
    try:
        if freq_or_grade_only:
            rows = con.execute(
                "SELECT literal FROM kanji WHERE grade IS NOT NULL OR jlpt IS NOT NULL OR freq IS NOT NULL"
            ).fetchall()
        else:
            rows = con.execute("SELECT literal FROM kanji").fetchall()
        return {r[0] for r in rows if r[0]}
    finally:
        con.close()


def build_jp_charset(
    full_dict_path: str,
    gaku_dict_db: str | None = None,
    profile: str = "jp_strict",
) -> Tuple[List[str], List[int], dict]:
    """Return (kept_dict_lines, kept_class_indices, stats).

    PaddleOCR CTCLabelDecode class layout:
      class 0                  = <blank>
      class 1 .. len(lines)    = full_dict_lines[0 .. len-1]
      class len(lines) + 1     = " " (use_space_char=True)
    """
    lines = [l.rstrip("\r\n") for l in open(full_dict_path, encoding="utf-8")]
    full_classes = len(lines) + 2

    jmdict_chars = extract_jmdict_chars(gaku_dict_db)
    kd2_important = extract_kanjidic_chars(gaku_dict_db, freq_or_grade_only=True)

    kept_lines: List[str] = []
    kept_class_indices: List[int] = [0]  # Always keep <blank> at class 0

    counts = {
        "jis0208": 0,
        "cp932_extra": 0,
        "jmdict_extra": 0,
        "kd2_extra": 0,
        "jp_core_extra": 0,
        "lookalike_sink_extra": 0,
    }

    for line_idx, ch in enumerate(lines):
        cls_idx = line_idx + 1
        keep = False
        if is_jis_x_0208(ch):
            keep = True
            counts["jis0208"] += 1
        elif is_jp_core(ch):
            keep = True
            counts["jp_core_extra"] += 1
        elif profile in ("jp_strict", "jp_full") and is_cp932(ch):
            keep = True
            counts["cp932_extra"] += 1
        elif profile in ("jp_strict", "jp_full") and ch in jmdict_chars:
            keep = True
            counts["jmdict_extra"] += 1
        elif profile == "jp_strict" and ch in kd2_important:
            keep = True
            counts["kd2_extra"] += 1
        elif ch in LOOKALIKE_CHARS or ch in SINK_CHARS:
            keep = True
            counts["lookalike_sink_extra"] += 1

        if keep:
            kept_lines.append(ch)
            kept_class_indices.append(cls_idx)

    # Always keep trailing space class at the final index
    kept_class_indices.append(len(lines) + 1)

    stats = {
        "profile": profile,
        "original_dict_lines": len(lines),
        "original_classes": full_classes,
        "pruned_dict_lines": len(kept_lines),
        "pruned_classes": len(kept_class_indices),
        "reduction_pct": round((1.0 - len(kept_class_indices) / full_classes) * 100.0, 2),
        "breakdown": counts,
    }
    return kept_lines, kept_class_indices, stats


def _dtype_for_tensor_type(ttype: int):
    # TFLite TensorType enum: 0=FLOAT32, 1=FLOAT16, 2=INT32, 3=UINT8, 9=INT8
    mapping = {
        0: np.float32,
        1: np.float16,
        2: np.int32,
        3: np.uint8,
        9: np.int8,
    }
    if ttype not in mapping:
        raise ValueError(f"Unsupported tensor type {ttype} for head slicing")
    return mapping[ttype]


def _slice_tensor_axis0(model, tensor_idx: int, keep_idx: np.ndarray) -> Tuple[int, int]:
    """Slice a constant tensor's buffer along axis 0 by keep_idx and update its shape."""
    sg = model.subgraphs[0]
    t = sg.tensors[tensor_idx]
    buf = model.buffers[t.buffer]
    if buf.data is None or len(buf.data) == 0:
        raise ValueError(f"Tensor {tensor_idx} ({t.name}) has no buffer data")
    dtype = _dtype_for_tensor_type(t.type)
    orig_shape = tuple(int(x) for x in t.shape)
    arr = np.frombuffer(bytes(buf.data), dtype=dtype).reshape(orig_shape)
    sliced = np.ascontiguousarray(arr[keep_idx])
    old_bytes = len(buf.data)
    buf.data = np.frombuffer(sliced.tobytes(), dtype=np.uint8)
    new_shape = list(sliced.shape)
    t.shape = np.array(new_shape, dtype=np.int32)
    if t.shapeSignature is not None and len(t.shapeSignature) == len(new_shape):
        t.shapeSignature = np.array(new_shape, dtype=np.int32)
    # Also slice per-channel quantization parameters if present on axis 0
    if t.quantization is not None and t.quantization.scale is not None and len(t.quantization.scale) == orig_shape[0]:
        t.quantization.scale = np.ascontiguousarray(np.asarray(t.quantization.scale, dtype=np.float32)[keep_idx])
        if t.quantization.zeroPoint is not None and len(t.quantization.zeroPoint) == orig_shape[0]:
            t.quantization.zeroPoint = np.ascontiguousarray(
                np.asarray(t.quantization.zeroPoint, dtype=np.int64)[keep_idx]
            )
    return old_bytes, len(buf.data)


def _update_tensor_last_dim(sg, tensor_idx: int, old_dim: int, new_dim: int) -> None:
    t = sg.tensors[tensor_idx]
    shape = [int(x) for x in t.shape]
    if shape[-1] != old_dim:
        raise ValueError(f"Tensor {tensor_idx} shape {shape} does not end in {old_dim}")
    shape[-1] = new_dim
    t.shape = np.array(shape, dtype=np.int32)
    if t.shapeSignature is not None and len(t.shapeSignature) == len(shape):
        sig = [int(x) for x in t.shapeSignature]
        if sig[-1] == old_dim:
            sig[-1] = new_dim
        t.shapeSignature = np.array(sig, dtype=np.int32)


def _update_tensor_axis0(sg, tensor_idx: int, old_dim: int, new_dim: int) -> None:
    t = sg.tensors[tensor_idx]
    shape = [int(x) for x in t.shape]
    if shape[0] != old_dim:
        raise ValueError(f"Tensor {tensor_idx} shape {shape} does not start with {old_dim}")
    shape[0] = new_dim
    t.shape = np.array(shape, dtype=np.int32)
    if t.shapeSignature is not None and len(t.shapeSignature) == len(shape):
        sig = [int(x) for x in t.shapeSignature]
        if sig[0] == old_dim:
            sig[0] = new_dim
        t.shapeSignature = np.array(sig, dtype=np.int32)


def prune_rec_tflite_head(
    input_tflite: str,
    output_tflite: str,
    keep_class_indices: Sequence[int],
) -> dict:
    """Surgically prune the final CTC FULLY_CONNECTED head of a PP-OCRv6 rec TFLite model."""
    model = flatbuffer_utils.read_model(input_tflite)
    sg = model.subgraphs[0]

    # Map tensor_idx -> producer operator index
    producer: dict[int, int] = {}
    for oi, op in enumerate(sg.operators):
        for out_tid in op.outputs:
            producer[int(out_tid)] = oi

    out_tid = int(sg.outputs[0])
    out_shape = [int(x) for x in sg.tensors[out_tid].shape]
    orig_classes = out_shape[-1]
    keep_idx = np.asarray(keep_class_indices, dtype=np.int64)
    new_classes = int(len(keep_idx))

    if keep_idx.min() < 0 or keep_idx.max() >= orig_classes:
        raise ValueError(f"keep_class_indices out of range [0, {orig_classes - 1}]")

    # Walk backward from output: SOFTMAX <- FULLY_CONNECTED
    last_op = sg.operators[producer[out_tid]]
    last_op_name = flatbuffer_utils.opcode_to_name(model, last_op.opcodeIndex)
    if last_op_name == "SOFTMAX":
        logits_tid = int(last_op.inputs[0])
        _update_tensor_last_dim(sg, out_tid, orig_classes, new_classes)
        fc_op = sg.operators[producer[logits_tid]]
    elif last_op_name == "FULLY_CONNECTED":
        logits_tid = out_tid
        fc_op = last_op
    else:
        raise RuntimeError(f"Unexpected final operator: {last_op_name}")

    fc_op_name = flatbuffer_utils.opcode_to_name(model, fc_op.opcodeIndex)
    if fc_op_name != "FULLY_CONNECTED":
        raise RuntimeError(f"Expected FULLY_CONNECTED before SOFTMAX, got {fc_op_name}")

    _update_tensor_last_dim(sg, logits_tid, orig_classes, new_classes)

    weight_tid = int(fc_op.inputs[1])
    bias_tid = int(fc_op.inputs[2]) if len(fc_op.inputs) > 2 and int(fc_op.inputs[2]) >= 0 else -1

    saved_bytes = 0
    for label, tid in [("weight", weight_tid), ("bias", bias_tid)]:
        if tid < 0:
            continue
        buf = model.buffers[sg.tensors[tid].buffer]
        if buf.data is not None and len(buf.data) > 0:
            old_b, new_b = _slice_tensor_axis0(model, tid, keep_idx)
            saved_bytes += old_b - new_b
        elif tid in producer:
            prod_op = sg.operators[producer[tid]]
            prod_name = flatbuffer_utils.opcode_to_name(model, prod_op.opcodeIndex)
            if prod_name != "DEQUANTIZE":
                raise RuntimeError(f"Expected DEQUANTIZE producing {label} tensor {tid}, got {prod_name}")
            src_tid = int(prod_op.inputs[0])
            old_b, new_b = _slice_tensor_axis0(model, src_tid, keep_idx)
            _update_tensor_axis0(sg, tid, orig_classes, new_classes)
            saved_bytes += old_b - new_b
        else:
            raise RuntimeError(f"Could not locate constant buffer for {label} tensor {tid}")

    os.makedirs(os.path.dirname(os.path.abspath(output_tflite)), exist_ok=True)
    flatbuffer_utils.write_model(model, output_tflite)

    return {
        "input_tflite": input_tflite,
        "output_tflite": output_tflite,
        "orig_classes": orig_classes,
        "new_classes": new_classes,
        "weight_bytes_saved": saved_bytes,
        "input_size_bytes": os.path.getsize(input_tflite),
        "output_size_bytes": os.path.getsize(output_tflite),
    }


def main() -> None:
    ap = argparse.ArgumentParser(description="Prune PP-OCRv6_small_rec CTC head to strict Japanese charset.")
    ap.add_argument("--rec-in", required=True, help="Input PP-OCRv6_small_rec .tflite path")
    ap.add_argument("--dict-in", required=True, help="Input full ppocrv6_dict.txt path")
    ap.add_argument("--gaku-dict-db", default=None, help="Optional gaku_dict.db for 100% JMdict kanji union")
    ap.add_argument("--profile", choices=["jp_compact", "jp_strict"], default="jp_strict")
    ap.add_argument("--rec-out", required=True, help="Output pruned .tflite path")
    ap.add_argument("--dict-out", required=True, help="Output pruned dict.txt path")
    ap.add_argument("--index-map-out", default=None, help="Optional JSON mapping kept class indices")
    args = ap.parse_args()

    kept_lines, kept_idx, stats = build_jp_charset(args.dict_in, args.gaku_dict_db, args.profile)
    os.makedirs(os.path.dirname(os.path.abspath(args.dict_out)), exist_ok=True)
    with open(args.dict_out, "w", encoding="utf-8", newline="\n") as f:
        for ch in kept_lines:
            f.write(ch + "\n")

    prune_info = prune_rec_tflite_head(args.rec_in, args.rec_out, kept_idx)
    report = {**stats, **prune_info}
    if args.index_map_out:
        with open(args.index_map_out, "w", encoding="utf-8") as f:
            json.dump({"stats": report, "kept_class_indices": kept_idx}, f, ensure_ascii=False, indent=2)

    print(json.dumps(report, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
