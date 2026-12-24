#!/usr/bin/env python3
"""Reference PP-OCRv6 pipeline (ONNX or TFLite) used to qualify converted models and to prototype
vertical-text handling. Mirrors the Kotlin implementation in :core:ocr.

python tools/ocr_ref.py fixtures  <outdir>              # render Japanese test images
python tools/ocr_ref.py run <det> <rec> <dict.txt> <img> [--vertical=rotate|reflow]
python tools/ocr_ref.py compare <det.onnx> <det.tflite> <rec.onnx> <rec.tflite> <dict> <imgdir>
"""
import glob
import os
import sys

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

DET = 736
REC_H, REC_W = 48, 640
MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)

FIXTURES = {
    "h_simple": ("今日は良い天気ですね。", "h"),
    "h_kanji": ("彼は図書館で難しい本を読んでいた。", "h"),
    "h_mixed": ("ゲームを始めますか？　はい／いいえ", "h"),
    "h_two_lines": ("魔法使いが現れた！\n勇者は剣を構えた。", "h"),
    "v_simple": ("今日は良い天気ですね。", "v"),
    "v_kanji": ("彼は図書館で難しい本を読んでいた。", "v"),
    "v_two_cols": ("吾輩は猫である。\n名前はまだ無い。", "v"),
}


def render(text, mode, font_path="C:/Windows/Fonts/YuGothM.ttc", size=34):
    font = ImageFont.truetype(font_path, size)
    lines = text.split("\n")
    pad = 20
    if mode == "h":
        w = max(int(font.getlength(l)) for l in lines) + pad * 2
        h = len(lines) * int(size * 1.6) + pad * 2
        img = Image.new("RGB", (w, h), "white")
        d = ImageDraw.Draw(img)
        for i, l in enumerate(lines):
            d.text((pad, pad + i * int(size * 1.6)), l, font=font, fill="black")
    else:
        n = max(len(l) for l in lines)
        colw = int(size * 1.6)
        w = len(lines) * colw + pad * 2
        h = n * int(size * 1.1) + pad * 2
        img = Image.new("RGB", (w, h), "white")
        d = ImageDraw.Draw(img)
        for ci, l in enumerate(lines):  # right-to-left columns
            x = w - pad - (ci + 1) * colw + (colw - size) // 2
            for j, ch in enumerate(l):
                y = pad + j * int(size * 1.1)
                if ch in "。、":
                    d.text((x + size // 2, y - size // 3), ch, font=font, fill="black")
                elif ch in "ー":
                    d.text((x, y), "丨", font=font, fill="black")
                else:
                    d.text((x, y), ch, font=font, fill="black")
    return img


class Runner:
    def __init__(self, path):
        self.path = path
        if path.endswith(".onnx"):
            import onnxruntime as ort
            self.s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
            self.kind = "onnx"
        else:
            from ai_edge_litert.interpreter import Interpreter
            self.s = Interpreter(model_path=path, num_threads=4)
            self.s.allocate_tensors()
            self.kind = "tfl"

    def __call__(self, nchw):
        if self.kind == "onnx":
            return self.s.run(None, {self.s.get_inputs()[0].name: nchw})[0]
        inp = self.s.get_input_details()[0]
        x = nchw.transpose(0, 2, 3, 1) if inp["shape"][-1] == 3 else nchw
        self.s.set_tensor(inp["index"], x.astype(np.float32))
        self.s.invoke()
        out = self.s.get_tensor(self.s.get_output_details()[0]["index"])
        if out.ndim == 4 and out.shape[-1] == 1:  # det NHWC
            out = out.transpose(0, 3, 1, 2)
        return out


def det_pre(bgr):
    h, w = bgr.shape[:2]
    s = min(DET / max(h, w), 1.0 if max(h, w) > DET else DET / max(h, w))
    nh, nw = max(32, int(round(h * s))), max(32, int(round(w * s)))
    nh, nw = min(DET, nh), min(DET, nw)
    img = cv2.resize(bgr, (nw, nh)).astype(np.float32) / 255.0
    img = (img - MEAN) / STD
    t = np.zeros((DET, DET, 3), np.float32)
    t[:nh, :nw] = img
    return t.transpose(2, 0, 1)[None], (nh / h, nw / w), (nh, nw)


def db_post(prob, scale, valid, thresh=0.2, box_thresh=0.45, unclip=1.4):
    import pyclipper
    p = prob[0, 0][: valid[0], : valid[1]]
    mask = (p > thresh).astype(np.uint8)
    contours, _ = cv2.findContours(mask, cv2.RETR_LIST, cv2.CHAIN_APPROX_SIMPLE)
    boxes = []
    for c in contours:
        if len(c) < 4:
            continue
        rect = cv2.minAreaRect(c)
        if min(rect[1]) < 3:
            continue
        x, y, bw, bh = cv2.boundingRect(c)
        m = np.zeros((bh, bw), np.uint8)
        cv2.fillPoly(m, [c.reshape(-1, 2) - [x, y]], 1)
        score = cv2.mean(p[y:y + bh, x:x + bw], m)[0]
        if score < box_thresh:
            continue
        pts = cv2.boxPoints(rect)
        area = cv2.contourArea(pts)
        length = cv2.arcLength(pts, True)
        dist = area * unclip / max(length, 1e-6)
        off = pyclipper.PyclipperOffset()
        off.AddPath([tuple(map(int, q)) for q in pts], pyclipper.JT_ROUND, pyclipper.ET_CLOSEDPOLYGON)
        exp = np.array(off.Execute(dist)[0])
        x0, y0 = exp.min(0)
        x1, y1 = exp.max(0)
        boxes.append([x0 / scale[1], y0 / scale[0], x1 / scale[1], y1 / scale[0], score])
    return boxes


def rec_pre(crop_bgr):
    h, w = crop_bgr.shape[:2]
    nw = min(REC_W, max(1, int(np.ceil(REC_H * w / h))))
    img = cv2.resize(crop_bgr, (nw, REC_H)).astype(np.float32) / 255.0
    img = (img - 0.5) / 0.5
    t = np.zeros((REC_H, REC_W, 3), np.float32)
    t[:, :nw] = img
    return t.transpose(2, 0, 1)[None], nw


def ctc(probs, chars, valid_w, k=5):
    T = probs.shape[1]
    tv = int(np.ceil(T * valid_w / REC_W))
    p = probs[0, :tv]
    idx = p.argmax(1)
    out = []
    prev = 0
    for t, i in enumerate(idx):
        if i != 0 and i != prev:
            out.append({"t0": t, "t1": t, "i": i, "p": p[t, i], "row": p[t]})
        elif i != 0 and i == prev and out:
            out[-1]["t1"] = t
            if p[t, i] > out[-1]["p"]:
                out[-1]["p"] = p[t, i]
                out[-1]["row"] = p[t]
        prev = i
    res = []
    for o in out:
        top = np.argsort(-o["row"])[:k]
        res.append((chars[o["i"]], float(o["p"]), [(chars[j], float(o["row"][j])) for j in top if j != 0]))
    return res


def load_dict(path):
    chars = ["<blank>"] + [l.rstrip("\n") for l in open(path, encoding="utf-8")] + [" "]
    return chars


def reflow(col_bgr):
    """Cut a vertical column into ~square glyph cells and lay them out horizontally (upright)."""
    h, w = col_bgr.shape[:2]
    g = cv2.cvtColor(col_bgr, cv2.COLOR_BGR2GRAY)
    ink = (g < 128).astype(np.uint8) if g.mean() > 127 else (g > 128).astype(np.uint8)
    rows = ink.sum(1)
    cells = []
    y = 0
    cell = w  # nominal glyph height == column width
    while y < h:
        y1 = min(h, y + cell)
        # snap cut to the emptiest row within +-25% of a cell
        lo, hi = int(y + cell * 0.75), int(min(h, y + cell * 1.25))
        if hi > lo and y1 < h:
            y1 = lo + int(np.argmin(rows[lo:hi]))
        if rows[y:y1].sum() > 0:
            cells.append(col_bgr[y:y1])
        y = max(y1, y + 1)
    if not cells:
        return col_bgr
    hh = max(c.shape[0] for c in cells)
    pad = lambda c: cv2.copyMakeBorder(c, 0, hh - c.shape[0], 0, 0, cv2.BORDER_REPLICATE)
    return np.concatenate([pad(c) for c in cells], 1)


def ocr(det, rec, chars, bgr, vertical="reflow"):
    t, scale, valid = det_pre(bgr)
    boxes = det_boxes = db_post(det(t), scale, valid)
    lines = []
    for x0, y0, x1, y1, s in boxes:
        x0, y0 = max(0, int(x0)), max(0, int(y0))
        x1, y1 = min(bgr.shape[1], int(x1)), min(bgr.shape[0], int(y1))
        crop = bgr[y0:y1, x0:x1]
        if crop.size == 0:
            continue
        is_v = crop.shape[0] >= crop.shape[1] * 1.5
        if is_v:
            crop = reflow(crop) if vertical == "reflow" else np.ascontiguousarray(np.rot90(crop, 1))
        x, vw = rec_pre(crop)
        r = ctc(rec(x), chars, vw)
        lines.append(((x0, y0, x1, y1), is_v, r))
    lines.sort(key=lambda l: (-l[0][2], l[0][1]) if l[1] else (l[0][1], l[0][0]))
    return lines


if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "fixtures":
        os.makedirs(sys.argv[2], exist_ok=True)
        for name, (text, mode) in FIXTURES.items():
            render(text, mode).save(os.path.join(sys.argv[2], name + ".png"))
            open(os.path.join(sys.argv[2], name + ".txt"), "w", encoding="utf-8").write(text.replace("\n", ""))
    elif cmd == "run":
        det, rec, chars = Runner(sys.argv[2]), Runner(sys.argv[3]), load_dict(sys.argv[4])
        mode = sys.argv[6].split("=")[1] if len(sys.argv) > 6 else "reflow"
        for box, v, r in ocr(det, rec, chars, cv2.imread(sys.argv[5]), mode):
            print("V" if v else "H", box, "".join(c for c, _, _ in r))
            for c, p, top in r:
                print("   ", c, f"{p:.3f}", " ".join(f"{a}:{b:.2f}" for a, b in top[:4]))
    elif cmd == "compare":
        dets = [Runner(sys.argv[2]), Runner(sys.argv[3])]
        recs = [Runner(sys.argv[4]), Runner(sys.argv[5])]
        chars = load_dict(sys.argv[6])
        for f in sorted(glob.glob(os.path.join(sys.argv[7], "*.png"))):
            truth = open(f[:-4] + ".txt", encoding="utf-8").read()
            bgr = cv2.imread(f)
            t, _, _ = det_pre(bgr)
            dd = np.abs(dets[0](t) - dets[1](t)).max()
            out = []
            for i in range(2):
                for vm in (["reflow", "rotate"] if os.path.basename(f).startswith("v") else ["-"]):
                    txt = "".join("".join(c for c, _, _ in r) for _, _, r in ocr(dets[i], recs[i], chars, bgr, vm))
                    out.append(f"{['onnx', 'tfl'][i]}/{vm}: {txt}")
            print(os.path.basename(f), f"det_maxdiff={dd:.4f}", "| truth:", truth)
            for o in out:
                print("    ", o)
