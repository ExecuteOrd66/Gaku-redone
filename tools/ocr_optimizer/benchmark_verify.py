#!/usr/bin/env python3
"""Real LiteRT 2.5.0 OCR Benchmark & Strict CER Non-Regression Verification Harness.

Mirrors PaddleOcr.kt / gaku-next/tools/ocr_ref.py exactly:
  - Dynamic det input size (736 or 640) read directly from model tensor shape
  - BGR ImageNet normalization for DBNet detector + DB post-processing
  - Vertical glyph-cell reflow for vertical columns (h >= 1.5 * w)
  - BGR [-1, 1] normalization for SVTR recognizer + CTC greedy + top-5 candidate decode
  - Exact Levenshtein Character Error Rate (CER), exact-match count, top-5 recall,
    detector probability max-abs-diff, box recall, mean box IoU, latency (median / p95),
    and zero-Flex-op + XNNPACK delegation checks.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import time
from typing import Dict, List, Tuple

import cv2
import numpy as np
import pyclipper
from ai_edge_litert.interpreter import Interpreter


MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_charset(dict_path: str) -> List[str]:
    """blank (0) + dict lines + space (last), matching PaddleOcr.loadCharset()."""
    with open(dict_path, encoding="utf-8") as f:
        lines = [l.rstrip("\r\n") for l in f]
    return [""] + lines + [" "]


def normalize_text(s: str) -> str:
    """Strip ASCII/fullwidth whitespace for fair OCR CER evaluation."""
    return "".join(ch for ch in s if not ch.isspace())


def levenshtein(a: str, b: str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        curr = [i]
        for j, cb in enumerate(b, 1):
            cost = 0 if ca == cb else 1
            curr.append(min(curr[-1] + 1, prev[j] + 1, prev[j - 1] + cost))
        prev = curr
    return prev[-1]


def box_iou(a: Tuple[float, float, float, float], b: Tuple[float, float, float, float]) -> float:
    x0 = max(a[0], b[0])
    y0 = max(a[1], b[1])
    x1 = min(a[2], b[2])
    y1 = min(a[3], b[3])
    inter = max(0.0, x1 - x0) * max(0.0, y1 - y0)
    area_a = max(0.0, a[2] - a[0]) * max(0.0, a[3] - a[1])
    area_b = max(0.0, b[2] - b[0]) * max(0.0, b[3] - b[1])
    union = area_a + area_b - inter
    return inter / union if union > 0 else 0.0


class LiteRtRunner:
    def __init__(self, path: str, num_threads: int = 4):
        self.path = path
        self.size_bytes = os.path.getsize(path)
        self.sha256 = sha256_file(path)
        self.itp = Interpreter(model_path=path, num_threads=num_threads)
        self.itp.allocate_tensors()
        self.inp = self.itp.get_input_details()[0]
        self.out = self.itp.get_output_details()[0]
        self.input_shape = [int(x) for x in self.inp["shape"]]
        self.output_shape = [int(x) for x in self.out["shape"]]
        ops = self.itp._get_ops_details()
        self.total_ops = len(ops)
        self.xnnpack_delegates = sum(1 for o in ops if o["op_name"] == "DELEGATE")
        self.flex_ops = [o["op_name"] for o in ops if "Flex" in o["op_name"]]
        self.is_nhwc = self.input_shape[-1] == 3

    def run(self, x_nhwc: np.ndarray) -> Tuple[np.ndarray, float]:
        x = x_nhwc if self.is_nhwc else x_nhwc.transpose(0, 3, 1, 2)
        self.itp.set_tensor(self.inp["index"], np.ascontiguousarray(x, dtype=np.float32))
        t0 = time.perf_counter()
        self.itp.invoke()
        dt_ms = (time.perf_counter() - t0) * 1000.0
        y = self.itp.get_tensor(self.out["index"]).copy()
        return y, dt_ms


def det_preprocess(bgr: np.ndarray, det_size: int) -> Tuple[np.ndarray, float, Tuple[int, int]]:
    h, w = bgr.shape[:2]
    s = min(det_size / max(h, w), 3.0)
    nw = max(1, min(det_size, int(round(w * s))))
    nh = max(1, min(det_size, int(round(h * s))))
    resized = cv2.resize(bgr, (nw, nh), interpolation=cv2.INTER_LINEAR).astype(np.float32) / 255.0
    norm = (resized - MEAN) / STD
    canvas = np.zeros((1, det_size, det_size, 3), dtype=np.float32)
    canvas[0, :nh, :nw] = norm
    return canvas, s, (nh, nw)


def db_postprocess(
    prob_raw: np.ndarray,
    scale: float,
    valid: Tuple[int, int],
    img_wh: Tuple[int, int],
    thresh: float = 0.2,
    box_thresh: float = 0.45,
    unclip: float = 1.4,
) -> List[Tuple[int, int, int, int, float]]:
    if prob_raw.ndim == 4 and prob_raw.shape[-1] == 1:
        p = prob_raw[0, : valid[0], : valid[1], 0]
    elif prob_raw.ndim == 4 and prob_raw.shape[1] == 1:
        p = prob_raw[0, 0, : valid[0], : valid[1]]
    else:
        raise ValueError(f"Unexpected det output shape: {prob_raw.shape}")

    mask = (p > thresh).astype(np.uint8)
    contours, _ = cv2.findContours(mask, cv2.RETR_LIST, cv2.CHAIN_APPROX_SIMPLE)
    w, h = img_wh
    boxes: List[Tuple[int, int, int, int, float]] = []
    for c in contours:
        if len(c) < 4:
            continue
        rect = cv2.minAreaRect(c)
        if min(rect[1]) < 3:
            continue
        x, y, bw, bh = cv2.boundingRect(c)
        m = np.zeros((bh, bw), np.uint8)
        cv2.fillPoly(m, [c.reshape(-1, 2) - [x, y]], 1)
        score = float(cv2.mean(p[y : y + bh, x : x + bw], m)[0])
        if score < box_thresh:
            continue
        pts = cv2.boxPoints(rect)
        area = cv2.contourArea(pts)
        length = cv2.arcLength(pts, True)
        dist = area * unclip / max(length, 1e-6)
        off = pyclipper.PyclipperOffset()
        off.AddPath([tuple(map(int, q)) for q in pts], pyclipper.JT_ROUND, pyclipper.ET_CLOSEDPOLYGON)
        expanded = off.Execute(dist)
        if not expanded:
            continue
        exp = np.array(expanded[0])
        x0, y0 = exp.min(0)
        x1, y1 = exp.max(0)
        l = max(0, min(w - 1, int(round(x0 / scale))))
        t = max(0, min(h - 1, int(round(y0 / scale))))
        r = max(l + 1, min(w, int(round(x1 / scale))))
        b = max(t + 1, min(h, int(round(y1 / scale))))
        boxes.append((l, t, r, b, score))
    return boxes


def reflow_vertical(col_bgr: np.ndarray) -> np.ndarray:
    h, w = col_bgr.shape[:2]
    g = cv2.cvtColor(col_bgr, cv2.COLOR_BGR2GRAY)
    # Estimate border luminance (matches PaddleOcr.kt borderColor logic for dark & light VN!)
    border_vals = np.concatenate([g[0, :], g[-1, :], g[:, 0], g[:, -1]])
    bg_lum = float(np.median(border_vals))
    ink = (np.abs(g.astype(np.float32) - bg_lum) > 50).astype(np.uint8)
    rows = ink.sum(axis=1)
    cells = []
    y = 0
    cell = max(w, 4)
    while y < h:
        y1 = min(h, y + cell)
        lo, hi = int(y + cell * 0.75), int(min(h, y + cell * 1.25))
        if hi > lo and y1 < h:
            y1 = lo + int(np.argmin(rows[lo:hi]))
        if rows[y:y1].sum() > 0:
            cells.append(col_bgr[y:y1])
        y = max(y1, y + 1)
    if not cells:
        return col_bgr
    hh = max(c.shape[0] for c in cells)
    bg_bgr = np.median(
        np.concatenate(
            [col_bgr[0, :, :], col_bgr[-1, :, :], col_bgr[:, 0, :], col_bgr[:, -1, :]], axis=0
        ),
        axis=0,
    ).astype(np.uint8)
    padded = []
    for c in cells:
        if c.shape[0] < hh:
            pad_blk = np.broadcast_to(bg_bgr, (hh - c.shape[0], c.shape[1], 3)).copy()
            padded.append(np.concatenate([c, pad_blk], axis=0))
        else:
            padded.append(c)
    return np.concatenate(padded, axis=1)


def rec_preprocess(crop_bgr: np.ndarray, rec_h: int, rec_w: int) -> Tuple[np.ndarray, int]:
    h, w = crop_bgr.shape[:2]
    nw = min(rec_w, max(1, int(np.ceil(rec_h * w / h))))
    resized = cv2.resize(crop_bgr, (nw, rec_h), interpolation=cv2.INTER_LINEAR).astype(np.float32) / 255.0
    norm = (resized - 0.5) / 0.5
    canvas = np.zeros((1, rec_h, rec_w, 3), dtype=np.float32)
    canvas[0, :, :nw] = norm
    return canvas, nw


def ctc_decode(probs: np.ndarray, charset: List[str], valid_w: int, rec_w: int, topk: int = 5):
    T = probs.shape[1]
    tv = min(T, int(np.ceil(T * valid_w / rec_w)))
    p = probs[0, :tv]
    idx = p.argmax(axis=1)
    spans = []
    prev = 0
    for t, i in enumerate(idx):
        i = int(i)
        if i != 0 and i != prev:
            spans.append({"i": i, "p": float(p[t, i]), "row": p[t]})
        elif i != 0 and i == prev and spans:
            if float(p[t, i]) > spans[-1]["p"]:
                spans[-1]["p"] = float(p[t, i])
                spans[-1]["row"] = p[t]
        prev = i
    out = []
    for sp in spans:
        ch = charset[sp["i"]]
        if not ch.strip():
            continue
        row = sp["row"]
        # Top-k non-blank indices via argpartition for speed
        k = min(topk + 1, row.shape[0])
        part = np.argpartition(-row, k - 1)[:k]
        part = part[np.argsort(-row[part])]
        cands = [charset[int(j)] for j in part if int(j) != 0 and charset[int(j)].strip()][:topk]
        out.append((ch, sp["p"], cands))
    return out


def order_lines(lines):
    if len(lines) < 2:
        return lines
    v_majority = sum(1 for l in lines if l[1]) * 2 > len(lines)
    if v_majority:
        return sorted(lines, key=lambda l: (-l[0][2], l[0][1]))
    # Group horizontal lines by row vertical overlap, then left-to-right (matches PaddleOcr.kt)
    s = sorted(lines, key=lambda l: l[0][1])
    rows = []
    for l in s:
        if rows:
            ref = rows[-1][0]
            ov = max(0, min(ref[0][3], l[0][3]) - max(ref[0][1], l[0][1]))
            min_h = min(ref[0][3] - ref[0][1], l[0][3] - l[0][1])
            if ov > 0.5 * min_h:
                rows[-1].append(l)
                continue
        rows.append([l])
    ordered = []
    for r in rows:
        ordered.extend(sorted(r, key=lambda l: l[0][0]))
    return ordered


def evaluate_pipeline(
    det_runner: LiteRtRunner,
    rec_runner: LiteRtRunner,
    charset: List[str],
    fixtures_dir: str,
    baseline_det_outputs: Dict[str, dict] | None = None,
    warmup: bool = True,
) -> dict:
    assert not det_runner.flex_ops, f"Flex ops in det: {det_runner.flex_ops}"
    assert not rec_runner.flex_ops, f"Flex ops in rec: {rec_runner.flex_ops}"

    det_size = det_runner.input_shape[1] if det_runner.is_nhwc else det_runner.input_shape[2]
    rec_h = rec_runner.input_shape[1] if rec_runner.is_nhwc else rec_runner.input_shape[2]
    rec_w = rec_runner.input_shape[2] if rec_runner.is_nhwc else rec_runner.input_shape[3]
    rec_classes = rec_runner.output_shape[-1]
    if rec_classes != len(charset):
        raise ValueError(f"Rec classes {rec_classes} != charset size {len(charset)}")

    manifest = json.load(open(os.path.join(fixtures_dir, "fixtures_manifest.json"), encoding="utf-8"))

    # Warmup once before timing
    if warmup:
        det_runner.run(np.zeros((1, det_size, det_size, 3), np.float32))
        rec_runner.run(np.zeros((1, rec_h, rec_w, 3), np.float32))

    det_times: List[float] = []
    rec_times: List[float] = []
    total_edits = 0
    total_chars = 0
    exact_matches = 0
    top5_hits = 0
    top5_total = 0
    all_confs: List[float] = []
    det_max_diffs: List[float] = []
    box_ious: List[float] = []
    box_matched = 0
    box_total_ref = 0
    per_fixture: List[dict] = []
    det_cache: Dict[str, dict] = {}
    cat_stats: Dict[str, List[int]] = {}  # category -> [edits, chars]

    for fx in manifest:
        img_path = os.path.join(fixtures_dir, fx["image"])
        bgr = cv2.imread(img_path)
        truth_norm = normalize_text(fx["truth"])

        x_det, scale, valid = det_preprocess(bgr, det_size)
        prob, dt_det = det_runner.run(x_det)
        det_times.append(dt_det)

        boxes = db_postprocess(prob, scale, valid, (bgr.shape[1], bgr.shape[0]))
        det_cache[fx["id"]] = {
            "det_size": det_size,
            "prob": prob[0, : valid[0], : valid[1], 0] if prob.shape[-1] == 1 else prob[0, 0, : valid[0], : valid[1]],
            "boxes": [b[:4] for b in boxes],
        }

        if baseline_det_outputs and fx["id"] in baseline_det_outputs:
            ref = baseline_det_outputs[fx["id"]]
            if ref["det_size"] == det_size and ref["prob"].shape == det_cache[fx["id"]]["prob"].shape:
                det_max_diffs.append(float(np.max(np.abs(det_cache[fx["id"]]["prob"] - ref["prob"]))))
            ref_boxes = ref["boxes"]
            cand_boxes = [b[:4] for b in boxes]
            box_total_ref += len(ref_boxes)
            for rb in ref_boxes:
                best_iou = max((box_iou(rb, cb) for cb in cand_boxes), default=0.0)
                box_ious.append(best_iou)
                if best_iou >= 0.5:
                    box_matched += 1

        lines = []
        for l, t, r, b, score in boxes:
            crop = bgr[t:b, l:r]
            if crop.size == 0:
                continue
            is_v = crop.shape[0] >= crop.shape[1] * 1.5
            seg = reflow_vertical(crop) if is_v else crop
            x_rec, vw = rec_preprocess(seg, rec_h, rec_w)
            probs, dt_rec = rec_runner.run(x_rec)
            rec_times.append(dt_rec)
            decoded = ctc_decode(probs, charset, vw, rec_w, topk=5)
            lines.append(((l, t, r, b), is_v, decoded))

        ordered = order_lines(lines)
        pred_chars = []
        pred_top5 = []
        for _, _, dec in ordered:
            for ch, conf, cands in dec:
                pred_chars.append(ch)
                pred_top5.append(cands)
                all_confs.append(conf)
        pred_norm = normalize_text("".join(pred_chars))

        edits = levenshtein(truth_norm, pred_norm)
        total_edits += edits
        total_chars += len(truth_norm)
        if edits == 0:
            exact_matches += 1

        # Top-5 char hit rate on length-aligned prefix/chars
        for idx_c, tc in enumerate(truth_norm):
            top5_total += 1
            if idx_c < len(pred_top5) and tc in pred_top5[idx_c]:
                top5_hits += 1

        cat = fx["category"]
        cat_stats.setdefault(cat, [0, 0])
        cat_stats[cat][0] += edits
        cat_stats[cat][1] += len(truth_norm)

        per_fixture.append(
            {
                "id": fx["id"],
                "category": cat,
                "boxes": len(boxes),
                "truth": truth_norm,
                "pred": pred_norm,
                "edits": edits,
                "cer_pct": round(100.0 * edits / max(1, len(truth_norm)), 2),
            }
        )

    cer_pct = 100.0 * total_edits / max(1, total_chars)
    cat_cer = {
        cat: round(100.0 * e / max(1, n), 2) for cat, (e, n) in sorted(cat_stats.items())
    }
    return {
        "det_model": os.path.basename(det_runner.path),
        "det_size_mb": round(det_runner.size_bytes / 1e6, 3),
        "det_input_shape": det_runner.input_shape,
        "det_xnnpack_delegates": det_runner.xnnpack_delegates,
        "rec_model": os.path.basename(rec_runner.path),
        "rec_size_mb": round(rec_runner.size_bytes / 1e6, 3),
        "rec_classes": rec_classes,
        "rec_xnnpack_delegates": rec_runner.xnnpack_delegates,
        "total_models_mb": round((det_runner.size_bytes + rec_runner.size_bytes) / 1e6, 3),
        "fixtures": len(manifest),
        "total_chars": total_chars,
        "total_edits": total_edits,
        "cer_pct": round(cer_pct, 3),
        "exact_match_count": exact_matches,
        "exact_match_pct": round(100.0 * exact_matches / max(1, len(manifest)), 1),
        "top5_char_recall_pct": round(100.0 * top5_hits / max(1, top5_total), 2),
        "mean_char_conf": round(float(np.mean(all_confs)) if all_confs else 0.0, 4),
        "det_prob_max_abs_diff": round(float(max(det_max_diffs)), 5) if det_max_diffs else None,
        "det_box_recall_pct": round(100.0 * box_matched / max(1, box_total_ref), 2) if box_total_ref else None,
        "det_mean_box_iou": round(float(np.mean(box_ious)), 4) if box_ious else None,
        "det_median_ms": round(float(np.median(det_times)), 1),
        "det_p95_ms": round(float(np.percentile(det_times, 95)), 1),
        "rec_median_ms": round(float(np.median(rec_times)), 1) if rec_times else 0.0,
        "rec_p95_ms": round(float(np.percentile(rec_times, 95)), 1) if rec_times else 0.0,
        "category_cer_pct": cat_cer,
        "per_fixture": per_fixture,
        "_det_cache": det_cache,
    }


def main() -> None:
    ap = argparse.ArgumentParser(description="Verify & benchmark a det+rec LiteRT 2.5.0 pipeline.")
    ap.add_argument("--det", required=True)
    ap.add_argument("--rec", required=True)
    ap.add_argument("--dict", required=True)
    ap.add_argument("--fixtures", required=True)
    ap.add_argument("--threads", type=int, default=4)
    args = ap.parse_args()

    det = LiteRtRunner(args.det, num_threads=args.threads)
    rec = LiteRtRunner(args.rec, num_threads=args.threads)
    chars = load_charset(args.dict)
    res = evaluate_pipeline(det, rec, chars, args.fixtures)
    res.pop("_det_cache", None)
    print(json.dumps(res, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
