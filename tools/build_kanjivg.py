"""Build app/src/main/assets/kanjivg/kanjivg.bin from a KanjiVG release (kanjivg-*-main.zip).

KanjiVG (c) Ulrich Apel and contributors, CC BY-SA 3.0 - https://kanjivg.tagaini.net / https://github.com/KanjiVG/kanjivg
The output is a derivative of KanjiVG and is distributed under the same licence.

Usage: python -I tools/build_kanjivg.py path/to/kanjivg-YYYYMMDD-main.zip app/src/main/assets/kanjivg/kanjivg.bin

Format (little endian):
  "KVG1" | u32 count | count * (u32 codepoint, u32 offset, u32 length), sorted by codepoint | blobs
Each blob is raw-deflated UTF-8 text, one line per stroke in order: "<numX>,<numY>|<svg path d>".
Variant files (kanji/xxxxx-Kaisho.svg etc.) are dropped; only stroke paths and stroke-number positions are kept.
"""
import re
import struct
import sys
import zipfile
import zlib
import xml.etree.ElementTree as ET

SVG = "{http://www.w3.org/2000/svg}"
NUM_RE = re.compile(r"matrix\(1 0 0 1 ([-\d.]+) ([-\d.]+)\)")


def tidy(d: str) -> str:
    d = re.sub(r"\s+", " ", d.strip())
    d = re.sub(r"\s*([A-Za-z])\s*", r"\1", d)
    d = re.sub(r"\s*,\s*", ",", d)
    return d.replace(" -", "-")


def num(s: str) -> str:
    return ("%.1f" % float(s)).rstrip("0").rstrip(".")


def parse(data: bytes):
    # strip the DOCTYPE (internal subset declares kvg attributes); ElementTree doesn't need it
    text = re.sub(rb"<!DOCTYPE.*?\]>", b"", data, flags=re.S)
    root = ET.fromstring(text)
    paths, nums = [], []
    for g in root.iter(SVG + "g"):
        gid = g.get("id", "")
        if gid.startswith("kvg:StrokePaths_"):
            paths = [p.get("d") for p in g.iter(SVG + "path")]
        elif gid.startswith("kvg:StrokeNumbers_"):
            for t in g.iter(SVG + "text"):
                m = NUM_RE.search(t.get("transform", ""))
                nums.append((num(m.group(1)), num(m.group(2))) if m else ("0", "0"))
    return paths, nums


def main(src, dst):
    entries = []
    with zipfile.ZipFile(src) as z:
        for name in z.namelist():
            m = re.fullmatch(r"kanji/([0-9a-f]{5})\.svg", name)
            if not m:
                continue  # variants like 05b57-Kaisho.svg
            cp = int(m.group(1), 16)
            paths, nums = parse(z.read(name))
            if not paths:
                continue
            lines = []
            for i, d in enumerate(paths):
                x, y = nums[i] if i < len(nums) else ("0", "0")
                lines.append(f"{x},{y}|{tidy(d)}")
            c = zlib.compressobj(9, zlib.DEFLATED, -15)
            blob = c.compress("\n".join(lines).encode()) + c.flush()
            entries.append((cp, blob))
    entries.sort()
    head = 8 + 12 * len(entries)
    out = bytearray(b"KVG1" + struct.pack("<I", len(entries)))
    off = head
    for cp, blob in entries:
        out += struct.pack("<III", cp, off, len(blob)); off += len(blob)
    for _, blob in entries:
        out += blob
    with open(dst, "wb") as f:
        f.write(out)
    print(f"{len(entries)} characters, {len(out)} bytes -> {dst}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
