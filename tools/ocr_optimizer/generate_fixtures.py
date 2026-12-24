#!/usr/bin/env python3
"""Generate a comprehensive Japanese OCR verification fixture suite.

Combines:
  1. Official gaku-next sample fixtures (copied verbatim from gaku-next/app/src/main/assets/samples)
  2. Synthetic Japanese screen renders across Noto Sans CJK JP, Noto Serif CJK JP, and IPAGothic:
     - Standard horizontal text, mixed kana/kanji/ASCII/punctuation
     - Dense 14px & 16px small kanji (game UI, confusable pairs, high-stroke kanji)
     - Rare JMdict / JIS-2 kanji (tests JP charset pruning non-regression!)
     - Dark-mode visual novel dialogue boxes & outlined JRPG text
     - Vertical single-column & multi-column manga/novel layouts
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
from pathlib import Path
from typing import Dict, List, Tuple

from PIL import Image, ImageDraw, ImageFont


FONT_PATHS = {
    "sans": ("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc", 0),
    "serif": ("/usr/share/fonts/opentype/noto/NotoSerifCJK-Regular.ttc", 2),
    "serif_bold": ("/usr/share/fonts/opentype/noto/NotoSerifCJK-Bold.ttc", 2),
    "ipag": ("/usr/share/fonts/opentype/ipafont-gothic/ipag.ttf", 0),
}


def load_font(key: str, size: int) -> ImageFont.FreeTypeFont:
    path, idx = FONT_PATHS[key]
    if not os.path.exists(path):
        # Fallback to first available JP font
        for p, i in FONT_PATHS.values():
            if os.path.exists(p):
                path, idx = p, i
                break
    return ImageFont.truetype(path, size, index=idx)


def render_horizontal(
    text: str,
    font_key: str = "sans",
    size: int = 32,
    bg=(255, 255, 255),
    fg=(0, 0, 0),
    outline=None,
    pad: int = 24,
) -> Image.Image:
    font = load_font(font_key, size)
    lines = text.split("\n")
    line_h = int(size * 1.55)
    w = max(int(font.getlength(l)) for l in lines) + pad * 2 + 12
    h = len(lines) * line_h + pad * 2
    img = Image.new("RGB", (w, h), bg)
    draw = ImageDraw.Draw(img)
    for i, line in enumerate(lines):
        x = pad
        y = pad + i * line_h
        if outline is not None:
            stroke_w = max(1, size // 14)
            draw.text((x, y), line, font=font, fill=fg, stroke_width=stroke_w, stroke_fill=outline)
        else:
            draw.text((x, y), line, font=font, fill=fg)
    return img


def render_vertical(
    text: str,
    font_key: str = "serif",
    size: int = 34,
    bg=(255, 255, 255),
    fg=(0, 0, 0),
    pad: int = 24,
) -> Image.Image:
    font = load_font(font_key, size)
    cols = text.split("\n")
    max_len = max(len(c) for c in cols)
    col_w = int(size * 1.65)
    step_y = int(size * 1.15)
    w = len(cols) * col_w + pad * 2
    h = max_len * step_y + pad * 2 + 10
    img = Image.new("RGB", (w, h), bg)
    draw = ImageDraw.Draw(img)
    for ci, col in enumerate(cols):  # right-to-left columns
        x = w - pad - (ci + 1) * col_w + (col_w - size) // 2
        for j, ch in enumerate(col):
            y = pad + j * step_y
            if ch in "。、":
                draw.text((x + size // 2, y - size // 3), ch, font=font, fill=fg)
            elif ch == "ー":
                draw.text((x, y), "丨", font=font, fill=fg)
            else:
                draw.text((x, y), ch, font=font, fill=fg)
    return img


SYNTHETIC_FIXTURES: List[dict] = [
    {
        "id": "syn_h_simple",
        "category": "horizontal",
        "mode": "h",
        "text": "今日は良い天気ですね。",
        "font": "sans",
        "size": 34,
    },
    {
        "id": "syn_h_mixed",
        "category": "horizontal",
        "mode": "h",
        "text": "ゲームを始めますか？はい／いいえ",
        "font": "sans",
        "size": 32,
    },
    {
        "id": "syn_h_katakana_num",
        "category": "horizontal",
        "mode": "h",
        "text": "レベル99のドラゴンに1280ダメージ！",
        "font": "ipag",
        "size": 30,
    },
    {
        "id": "syn_h_multiline_novel",
        "category": "horizontal",
        "mode": "h",
        "text": "夕暮れの商店街を歩きながら、\n彼女は古い記憶を静かに思い返した。",
        "font": "serif",
        "size": 30,
    },
    {
        "id": "syn_h_subtitles",
        "category": "horizontal",
        "mode": "h",
        "text": "「約束したじゃないか、必ず戻ってくるって」",
        "font": "sans",
        "size": 30,
    },
    {
        "id": "syn_small14_dense_kanji",
        "category": "tiny_kanji_14px",
        "mode": "h",
        "text": "憂鬱な議論が響き、複雑な意識が交錯する。",
        "font": "sans",
        "size": 14,
    },
    {
        "id": "syn_small16_lookalikes",
        "category": "tiny_kanji_16px",
        "mode": "h",
        "text": "微妙な特徴を待ち、緑の縁を持つ鍵を探した。",
        "font": "sans",
        "size": 16,
    },
    {
        "id": "syn_small14_rpg_menu",
        "category": "tiny_kanji_14px",
        "mode": "h",
        "text": "装備変更　魔法一覧　状態確認\n作戦設定　記録保存　終了する",
        "font": "ipag",
        "size": 14,
    },
    {
        "id": "syn_small16_high_stroke",
        "category": "tiny_kanji_16px",
        "mode": "h",
        "text": "薔薇の香りが漂い、曖昧な躊躇を吹き飛ばす。",
        "font": "serif",
        "size": 16,
    },
    {
        "id": "syn_rare_jmdict_kanji",
        "category": "rare_jmdict",
        "mode": "h",
        "text": "綺麗な醤油皿の横で、彼女は小さく囁いた。",
        "font": "serif",
        "size": 28,
    },
    {
        "id": "syn_vn_dark_box",
        "category": "vn_dark",
        "mode": "h",
        "text": "「まさか、この遺跡が千年前の図書館だったとは……」\n「急ごう、もうすぐ夜が明けてしまう」",
        "font": "sans",
        "size": 26,
        "bg": (18, 22, 36),
        "fg": (245, 248, 255),
    },
    {
        "id": "syn_vn_dark_serif",
        "category": "vn_dark",
        "mode": "h",
        "text": "月明かりの下、白い雪が音もなく降り積もる。",
        "font": "serif_bold",
        "size": 28,
        "bg": (12, 16, 24),
        "fg": (255, 244, 214),
    },
    {
        "id": "syn_game_outlined",
        "category": "game_ui",
        "mode": "h",
        "text": "古の封印が解かれ、新たな冒険が始まる！",
        "font": "sans",
        "size": 28,
        "bg": (55, 72, 95),
        "fg": (255, 255, 255),
        "outline": (15, 15, 20),
    },
    {
        "id": "syn_game_status",
        "category": "game_ui",
        "mode": "h",
        "text": "攻撃力345　防御力210　素早さ188",
        "font": "ipag",
        "size": 22,
        "bg": (24, 34, 68),
        "fg": (240, 248, 255),
    },
    {
        "id": "syn_v_novel_serif",
        "category": "vertical",
        "mode": "v",
        "text": "静かな森の奥で古い時計が鳴った。",
        "font": "serif",
        "size": 34,
    },
    {
        "id": "syn_v_two_cols_gothic",
        "category": "vertical",
        "mode": "v",
        "text": "雨が降り始めた。\n傘を忘れてしまった。",
        "font": "sans",
        "size": 32,
    },
    {
        "id": "syn_v_dense_kanji",
        "category": "vertical",
        "mode": "v",
        "text": "図書館で歴史と哲学の書物を読む。",
        "font": "serif",
        "size": 32,
    },
    {
        "id": "syn_v_dark_vn",
        "category": "vertical",
        "mode": "v",
        "text": "星が瞬く夜空を見上げる。",
        "font": "serif",
        "size": 34,
        "bg": (18, 20, 30),
        "fg": (245, 245, 250),
    },
    # --- Brutal real-world stress fixtures (tiny 12px, JPEG q35, blur, low-contrast, tight vertical) ---
    {
        "id": "stress_12px_dense_kanji",
        "category": "stress_tiny12",
        "mode": "h",
        "text": "複雑な議論と繊細な認識が響き合う。",
        "font": "sans",
        "size": 12,
    },
    {
        "id": "stress_jpeg35_vn",
        "category": "stress_jpeg",
        "mode": "h",
        "text": "「大丈夫、きっと明日は晴れるはずだよ」",
        "font": "sans",
        "size": 24,
        "bg": (22, 28, 44),
        "fg": (235, 240, 250),
        "jpeg_quality": 35,
    },
    {
        "id": "stress_blur_16px",
        "category": "stress_blur",
        "mode": "h",
        "text": "静寂の図書館で禁断の魔導書を開いた。",
        "font": "serif",
        "size": 16,
        "blur_radius": 0.7,
    },
    {
        "id": "stress_low_contrast_vn",
        "category": "stress_low_contrast",
        "mode": "h",
        "text": "霧の向こうに古い灯台の光が見えた。",
        "font": "sans",
        "size": 24,
        "bg": (48, 54, 66),
        "fg": (148, 156, 168),
    },
    {
        "id": "stress_gradient_jrpg",
        "category": "stress_gradient",
        "mode": "h",
        "text": "経験値を450獲得！レベルが上がった！",
        "font": "ipag",
        "size": 24,
        "gradient_bg": ((20, 45, 95), (70, 28, 88)),
        "fg": (255, 252, 220),
        "outline": (10, 12, 20),
    },
    {
        "id": "stress_long_subtitle",
        "category": "stress_long_line",
        "mode": "h",
        "text": "東京駅から新幹線に乗って京都の古い寺院を巡る旅に出かけた。",
        "font": "sans",
        "size": 24,
    },
    {
        "id": "stress_v_3col_manga",
        "category": "stress_vertical",
        "mode": "v",
        "text": "風が強く吹く。\n雲が流れていく。\n夜が近づいている。",
        "font": "serif",
        "size": 26,
    },
    {
        "id": "stress_jpeg35_small15",
        "category": "stress_jpeg",
        "mode": "h",
        "text": "微妙な徴候を見逃さず、慎重に判断せよ。",
        "font": "sans",
        "size": 15,
        "jpeg_quality": 35,
    },
    {
        "id": "stress_halfwidth_kata",
        "category": "stress_mixed",
        "mode": "h",
        "text": "HP120/250 MP45 ｱｲﾃﾑ使用",
        "font": "ipag",
        "size": 22,
        "bg": (16, 20, 28),
        "fg": (240, 245, 255),
    },
    {
        "id": "stress_rare_vn_kanji",
        "category": "rare_jmdict",
        "mode": "h",
        "text": "憂鬱な表情を浮かべ、曖昧に微笑んで頷いた。",
        "font": "serif",
        "size": 22,
        "bg": (20, 18, 28),
        "fg": (245, 240, 232),
    },
]


def _apply_effects(img: Image.Image, spec: dict) -> Image.Image:
    import io
    from PIL import ImageFilter

    if spec.get("gradient_bg"):
        c0, c1 = spec["gradient_bg"]
        w, h = img.size
        # Re-render on gradient background
        bg_img = Image.new("RGB", (w, h))
        px = bg_img.load()
        for y in range(h):
            t = y / max(1, h - 1)
            r = int(c0[0] * (1 - t) + c1[0] * t)
            g = int(c0[1] * (1 - t) + c1[1] * t)
            b = int(c0[2] * (1 - t) + c1[2] * t)
            for x in range(w):
                px[x, y] = (r, g, b)
        font = load_font(spec.get("font", "sans"), spec.get("size", 24))
        draw = ImageDraw.Draw(bg_img)
        pad = 24
        outline = tuple(spec["outline"]) if spec.get("outline") else None
        fg = tuple(spec.get("fg", (255, 255, 255)))
        for i, line in enumerate(spec["text"].split("\n")):
            y = pad + i * int(spec.get("size", 24) * 1.55)
            if outline:
                sw = max(1, spec.get("size", 24) // 14)
                draw.text((pad, y), line, font=font, fill=fg, stroke_width=sw, stroke_fill=outline)
            else:
                draw.text((pad, y), line, font=font, fill=fg)
        img = bg_img

    if spec.get("blur_radius"):
        img = img.filter(ImageFilter.GaussianBlur(radius=float(spec["blur_radius"])))
    if spec.get("jpeg_quality"):
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=int(spec["jpeg_quality"]))
        buf.seek(0)
        img = Image.open(buf).convert("RGB")
    return img


def generate_fixtures(out_dir: str, gaku_next_samples_dir: str | None = None) -> List[dict]:
    os.makedirs(out_dir, exist_ok=True)
    manifest: List[dict] = []

    # 1. Copy official gaku-next samples
    if gaku_next_samples_dir and os.path.isdir(gaku_next_samples_dir):
        for fname in sorted(os.listdir(gaku_next_samples_dir)):
            if not fname.endswith(".png"):
                continue
            stem = fname[:-4]
            src_png = os.path.join(gaku_next_samples_dir, fname)
            src_txt = os.path.join(gaku_next_samples_dir, stem + ".txt")
            if not os.path.exists(src_txt):
                continue
            dst_png = os.path.join(out_dir, f"gakunext_{stem}.png")
            dst_txt = os.path.join(out_dir, f"gakunext_{stem}.txt")
            shutil.copy2(src_png, dst_png)
            truth = open(src_txt, encoding="utf-8").read().strip()
            open(dst_txt, "w", encoding="utf-8").write(truth)
            manifest.append(
                {
                    "id": f"gakunext_{stem}",
                    "category": "gaku_next_official",
                    "mode": "v" if stem.startswith("v_") else "h",
                    "image": os.path.basename(dst_png),
                    "truth": truth,
                }
            )

    # 2. Render synthetic stress fixtures
    for spec in SYNTHETIC_FIXTURES:
        if spec["mode"] == "h":
            img = render_horizontal(
                spec["text"],
                font_key=spec.get("font", "sans"),
                size=spec.get("size", 32),
                bg=tuple(spec.get("bg", (255, 255, 255))),
                fg=tuple(spec.get("fg", (0, 0, 0))),
                outline=tuple(spec["outline"]) if spec.get("outline") else None,
            )
        else:
            img = render_vertical(
                spec["text"],
                font_key=spec.get("font", "serif"),
                size=spec.get("size", 34),
                bg=tuple(spec.get("bg", (255, 255, 255))),
                fg=tuple(spec.get("fg", (0, 0, 0))),
            )
        img = _apply_effects(img, spec)
        png_name = f"{spec['id']}.png"
        txt_name = f"{spec['id']}.txt"
        img.save(os.path.join(out_dir, png_name))
        truth = spec["text"].replace("\n", "")
        open(os.path.join(out_dir, txt_name), "w", encoding="utf-8").write(truth)
        manifest.append(
            {
                "id": spec["id"],
                "category": spec["category"],
                "mode": spec["mode"],
                "image": png_name,
                "truth": truth,
                "font_size": spec.get("size"),
            }
        )

    with open(os.path.join(out_dir, "fixtures_manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    return manifest


def main() -> None:
    ap = argparse.ArgumentParser(description="Generate JP OCR benchmark fixtures.")
    ap.add_argument("--out-dir", required=True)
    ap.add_argument(
        "--gaku-next-samples",
        default="/home/antigravity/ExecuteOrd66/gaku-next/app/src/main/assets/samples",
    )
    args = ap.parse_args()
    manifest = generate_fixtures(args.out_dir, args.gaku_next_samples)
    print(f"Generated {len(manifest)} fixtures in {args.out_dir}")


if __name__ == "__main__":
    main()
