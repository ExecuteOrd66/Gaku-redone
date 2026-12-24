#!/usr/bin/env python3
"""Build app/src/main/assets/kanjivg/kanjivg.bin in KVG2 (Zstd-19 + trained dict + 16 KB frames)
or legacy KVG1 format from either a KanjiVG release zip (`kanjivg-*-main.zip`) or an existing
KVG1 `kanjivg.bin`.

KanjiVG (c) Ulrich Apel and contributors, CC BY-SA 3.0 - https://kanjivg.tagaini.net / https://github.com/KanjiVG/kanjivg
The output is a derivative of KanjiVG and is distributed under the same licence.

Usage:
  # Convert existing KVG1 kanjivg.bin -> KVG2 (in-place safe via atomic write + 100% round-trip verify):
  python3 tools/build_kanjivg.py app/src/main/assets/kanjivg/kanjivg.bin app/src/main/assets/kanjivg/kanjivg.bin --verify

  # Build KVG2 from a KanjiVG release archive:
  python3 tools/build_kanjivg.py path/to/kanjivg-YYYYMMDD-main.zip app/src/main/assets/kanjivg/kanjivg.bin --verify

  # Build legacy KVG1:
  python3 tools/build_kanjivg.py path/to/kanjivg-YYYYMMDD-main.zip kanjivg_v1.bin --format kvg1

KVG2 Format (little-endian):
  Header (32 bytes):
    magic         : 4s  ("KVG2")
    glyph_count   : u32
    frame_count   : u32
    dict_off      : u32 (file offset of trained Zstd dictionary)
    dict_len      : u32 (byte length of trained Zstd dictionary)
    index_off     : u32 (file offset of sorted GlyphEntry[glyph_count])
    frame_dir_off : u32 (file offset of FrameEntry[frame_count])
    pool_off      : u32 (file offset of concatenated Zstd-compressed frames)
  GlyphEntry (12 bytes, sorted by cp ascending):
    cp            : u32 (Unicode codepoint)
    frame_id      : u16 (index into FrameEntry directory)
    in_frame_off  : u16 (byte offset inside decompressed frame)
    raw_len       : u16 (UTF-8 byte length of glyph text inside decompressed frame)
    pad           : u16 (0)
  FrameEntry (12 bytes):
    comp_off      : u32 (byte offset relative to pool_off)
    comp_len      : u32 (compressed Zstd frame length in bytes)
    raw_len       : u32 (uncompressed frame length in bytes, <= 16384)
  Each glyph payload is UTF-8 text, one line per stroke in order: "<numX>,<numY>|<svg path d>".
"""

import argparse
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
import zlib

SVG = "{http://www.w3.org/2000/svg}"
NUM_RE = re.compile(r"matrix\(1 0 0 1 ([-\d.]+) ([-\d.]+)\)")

KVG2_HEADER_FMT = "<4sIIIIIII"
KVG2_HEADER_SIZE = struct.calcsize(KVG2_HEADER_FMT)
KVG2_GLYPH_FMT = "<IHHHH"
KVG2_GLYPH_SIZE = struct.calcsize(KVG2_GLYPH_FMT)
KVG2_FRAME_FMT = "<III"
KVG2_FRAME_SIZE = struct.calcsize(KVG2_FRAME_FMT)


def tidy(d: str) -> str:
    d = re.sub(r"\s+", " ", d.strip())
    d = re.sub(r"\s*([A-Za-z])\s*", r"\1", d)
    d = re.sub(r"\s*,\s*", ",", d)
    return d.replace(" -", "-")


def num(s: str) -> str:
    return ("%.1f" % float(s)).rstrip("0").rstrip(".")


def parse_svg(data: bytes):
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


def load_from_zip(src: Path) -> list[tuple[int, bytes]]:
    entries: list[tuple[int, bytes]] = []
    with zipfile.ZipFile(src) as z:
        for name in z.namelist():
            m = re.fullmatch(r"kanji/([0-9a-f]{5})\.svg", name)
            if not m:
                continue  # variants like 05b57-Kaisho.svg
            cp = int(m.group(1), 16)
            paths, nums = parse_svg(z.read(name))
            if not paths:
                continue
            lines = []
            for i, d in enumerate(paths):
                x, y = nums[i] if i < len(nums) else ("0", "0")
                lines.append(f"{x},{y}|{tidy(d)}")
            raw = "\n".join(lines).encode("utf-8")
            entries.append((cp, raw))
    entries.sort(key=lambda e: e[0])
    return entries


def load_from_kvg1(src: Path) -> list[tuple[int, bytes]]:
    data = src.read_bytes()
    if len(data) < 8 or data[:4] != b"KVG1":
        raise ValueError(f"{src} is not a KVG1 file")
    (count,) = struct.unpack_from("<I", data, 4)
    entries: list[tuple[int, bytes]] = []
    for i in range(count):
        cp, off, length = struct.unpack_from("<III", data, 8 + i * 12)
        raw = zlib.decompress(data[off : off + length], -15)
        entries.append((cp, raw))
    entries.sort(key=lambda e: e[0])
    return entries


def load_from_kvg2(src: Path) -> list[tuple[int, bytes]]:
    data = src.read_bytes()
    if len(data) < KVG2_HEADER_SIZE or data[:4] != b"KVG2":
        raise ValueError(f"{src} is not a KVG2 file")
    (
        _magic,
        glyph_count,
        frame_count,
        dict_off,
        dict_len,
        index_off,
        frame_dir_off,
        pool_off,
    ) = struct.unpack_from(KVG2_HEADER_FMT, data, 0)
    dict_bytes = data[dict_off : dict_off + dict_len]

    with tempfile.TemporaryDirectory(prefix="kvg2_read_") as td:
        dict_path = Path(td) / "kvg2.dict"
        if dict_bytes:
            dict_path.write_bytes(dict_bytes)

        def decode_frame(fid: int) -> bytes:
            comp_off, comp_len, raw_len = struct.unpack_from(
                KVG2_FRAME_FMT, data, frame_dir_off + fid * KVG2_FRAME_SIZE
            )
            comp = data[pool_off + comp_off : pool_off + comp_off + comp_len]
            cmd = ["zstd", "-d", "--stdout", "-q"]
            if dict_bytes:
                cmd.extend(["-D", str(dict_path)])
            res = subprocess.run(cmd, input=comp, stdout=subprocess.PIPE, check=True)
            if len(res.stdout) != raw_len:
                raise ValueError(
                    f"Frame {fid} length mismatch: decoded {len(res.stdout)} != expected {raw_len}"
                )
            return res.stdout

        with ThreadPoolExecutor(max_workers=min(8, os.cpu_count() or 4)) as ex:
            frames = list(ex.map(decode_frame, range(frame_count)))

    entries: list[tuple[int, bytes]] = []
    for i in range(glyph_count):
        cp, fid, in_off, raw_len, _pad = struct.unpack_from(
            KVG2_GLYPH_FMT, data, index_off + i * KVG2_GLYPH_SIZE
        )
        raw = frames[fid][in_off : in_off + raw_len]
        entries.append((cp, raw))
    return entries


def load_entries(src: Path) -> list[tuple[int, bytes]]:
    with src.open("rb") as f:
        head = f.read(4)
    if head == b"KVG1":
        return load_from_kvg1(src)
    if head == b"KVG2":
        return load_from_kvg2(src)
    if head[:2] == b"PK":
        return load_from_zip(src)
    raise ValueError(f"Unsupported input format for {src}: magic={head!r}")


def build_kvg1(entries: list[tuple[int, bytes]]) -> bytes:
    compressed: list[tuple[int, bytes]] = []
    for cp, raw in entries:
        c = zlib.compressobj(9, zlib.DEFLATED, -15)
        blob = c.compress(raw) + c.flush()
        compressed.append((cp, blob))
    head = 8 + 12 * len(compressed)
    out = bytearray(b"KVG1" + struct.pack("<I", len(compressed)))
    off = head
    for cp, blob in compressed:
        out += struct.pack("<III", cp, off, len(blob))
        off += len(blob)
    for _, blob in compressed:
        out += blob
    return bytes(out)


def train_zstd_dict(entries: list[tuple[int, bytes]], dict_size: int) -> bytes:
    if dict_size <= 0:
        return b""
    with tempfile.TemporaryDirectory(prefix="kvg2_train_") as td:
        samples_dir = Path(td) / "samples"
        samples_dir.mkdir()
        # Use up to 2000 evenly distributed glyph samples for fast, high-quality dictionary training
        step = max(1, len(entries) // 2000)
        sample_files: list[str] = []
        for idx in range(0, len(entries), step):
            cp, raw = entries[idx]
            p = samples_dir / f"{cp:05x}.txt"
            p.write_bytes(raw)
            sample_files.append(str(p))
        dict_out = Path(td) / "trained.dict"
        subprocess.run(
            [
                "zstd",
                "--train",
                f"--maxdict={dict_size}",
                "-q",
                "-o",
                str(dict_out),
                *sample_files,
            ],
            check=True,
        )
        return dict_out.read_bytes()


def build_kvg2(
    entries: list[tuple[int, bytes]],
    frame_target: int = 16384,
    dict_size: int = 16384,
    level: int = 19,
) -> bytes:
    if frame_target > 65535:
        raise ValueError("frame_target must fit in u16 (<= 65535)")

    # Pack sorted glyphs greedily into <= frame_target raw frames
    raw_frames: list[bytearray] = []
    glyph_index: list[tuple[int, int, int, int]] = []  # (cp, frame_id, in_frame_off, raw_len)

    cur_frame = bytearray()
    for cp, raw in entries:
        if len(raw) > 65535:
            raise ValueError(f"Glyph U+{cp:04X} payload too large ({len(raw)} bytes)")
        if cur_frame and len(cur_frame) + len(raw) > frame_target:
            raw_frames.append(cur_frame)
            cur_frame = bytearray()
        fid = len(raw_frames)
        if fid > 65535:
            raise ValueError("Too many frames to fit in u16 frame_id")
        in_off = len(cur_frame)
        cur_frame.extend(raw)
        glyph_index.append((cp, fid, in_off, len(raw)))
    if cur_frame:
        raw_frames.append(cur_frame)

    dict_bytes = train_zstd_dict(entries, dict_size)

    with tempfile.TemporaryDirectory(prefix="kvg2_comp_") as td:
        dict_path = Path(td) / "kvg2.dict"
        if dict_bytes:
            dict_path.write_bytes(dict_bytes)

        def compress_frame(raw_frame: bytearray) -> bytes:
            cmd = ["zstd", f"-{level}", "--stdout", "-q"]
            if dict_bytes:
                cmd.extend(["-D", str(dict_path)])
            res = subprocess.run(cmd, input=bytes(raw_frame), stdout=subprocess.PIPE, check=True)
            return res.stdout

        with ThreadPoolExecutor(max_workers=min(8, os.cpu_count() or 4)) as ex:
            comp_frames = list(ex.map(compress_frame, raw_frames))

    dict_off = KVG2_HEADER_SIZE
    dict_len = len(dict_bytes)
    # 4-byte align index_off
    dict_pad = (-dict_len) & 3
    index_off = dict_off + dict_len + dict_pad
    frame_dir_off = index_off + len(glyph_index) * KVG2_GLYPH_SIZE
    pool_off = frame_dir_off + len(comp_frames) * KVG2_FRAME_SIZE

    out = bytearray()
    out += struct.pack(
        KVG2_HEADER_FMT,
        b"KVG2",
        len(glyph_index),
        len(comp_frames),
        dict_off,
        dict_len,
        index_off,
        frame_dir_off,
        pool_off,
    )
    out += dict_bytes
    out += b"\x00" * dict_pad

    for cp, fid, in_off, raw_len in glyph_index:
        out += struct.pack(KVG2_GLYPH_FMT, cp, fid, in_off, raw_len, 0)

    comp_off = 0
    for comp, raw_f in zip(comp_frames, raw_frames):
        out += struct.pack(KVG2_FRAME_FMT, comp_off, len(comp), len(raw_f))
        comp_off += len(comp)

    for comp in comp_frames:
        out += comp

    return bytes(out)


def verify_kvg2(dst: Path, expected: list[tuple[int, bytes]]) -> None:
    decoded = load_from_kvg2(dst)
    if len(decoded) != len(expected):
        raise AssertionError(f"Glyph count mismatch: {len(decoded)} != {len(expected)}")
    for idx, ((cp_a, raw_a), (cp_b, raw_b)) in enumerate(zip(expected, decoded)):
        if cp_a != cp_b or raw_a != raw_b:
            raise AssertionError(
                f"Mismatch at index {idx}: expected U+{cp_a:04X} ({len(raw_a)} B), "
                f"got U+{cp_b:04X} ({len(raw_b)} B)"
            )
    print(f"[verify] KVG2 100.00% byte-for-byte identical round-trip across all {len(decoded)} glyphs!")


def main() -> int:
    ap = argparse.ArgumentParser(description="Build KanjiVG KVG2/KVG1 binary asset")
    ap.add_argument("src", type=Path, help="Input KanjiVG .zip or existing KVG1/KVG2 .bin")
    ap.add_argument("dst", type=Path, help="Output .bin path")
    ap.add_argument("--format", choices=("kvg2", "kvg1"), default="kvg2", help="Output format (default: kvg2)")
    ap.add_argument("--frame-size", type=int, default=16384, help="KVG2 raw frame target in bytes (default: 16384)")
    ap.add_argument("--dict-size", type=int, default=16384, help="KVG2 trained Zstd dict size in bytes (default: 16384)")
    ap.add_argument("--level", type=int, default=19, help="Zstd compression level (default: 19)")
    ap.add_argument("--verify", action="store_true", help="Verify 100% byte-for-byte round-trip after writing")
    args = ap.parse_args()

    entries = load_entries(args.src)
    total_raw = sum(len(raw) for _, raw in entries)

    if args.format == "kvg1":
        out = build_kvg1(entries)
    else:
        out = build_kvg2(entries, frame_target=args.frame_size, dict_size=args.dict_size, level=args.level)

    args.dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = args.dst.with_suffix(args.dst.suffix + ".tmp")
    tmp.write_bytes(out)
    tmp.replace(args.dst)

    print(
        f"[{args.format.upper()}] {len(entries)} characters, "
        f"{total_raw:,} B raw -> {len(out):,} B ({len(out) / (1024 * 1024):.2f} MiB, "
        f"{total_raw / len(out):.2f}x) -> {args.dst}"
    )

    if args.verify and args.format == "kvg2":
        verify_kvg2(args.dst, entries)

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
