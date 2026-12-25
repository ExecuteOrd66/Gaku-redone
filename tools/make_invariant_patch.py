#!/usr/bin/env python3
"""
tools/make_invariant_patch.py

Generates a build-invariant BSDIFF40 delta patch (.patch) between two Gaku-redone APKs.
Only copies stored uncompressed (compress_type == 0) prebuilt `lib/*/*.so` and `assets/*`
entries whose raw payload bytes match identically between `--old` and `--new` at `--old`'s
fixed offset — strictly excluding `libgaku_native.so`, `assets/dexopt/*`, `classes*.dex`,
`res/*`, `resources.arsc`, `META-INF/*`, the APK Signing Block, and the ZIP Central Directory.

Because only build-invariant, page/asset-aligned prebuilt payloads are referenced from `--old`
(with `diff = 0`) and all remaining target bytes are emitted via the bzip2 `extra` stream,
the resulting patch cleanly reconstructs the exact signed target APK even when the installed
base APK was compiled on a different host (e.g., differing GNU build-id in `libgaku_native.so`,
`META-INF/version-control-info.textproto`, or ZIP/signing tail length).
"""

import argparse
import bz2
import hashlib
import io
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path
from typing import Dict, List, Tuple

BSDIFF40_MAGIC = b"BSDIFF40"
HEADER_SIZE = 32


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(64 * 1024):
            h.update(chunk)
    return h.hexdigest()


def write_off_t(val: int) -> bytes:
    """Encodes a 64-bit signed integer using bsdiff sign-magnitude little-endian format."""
    neg = val < 0
    if neg:
        val = -val
    buf = bytearray(8)
    for i in range(8):
        buf[i] = val & 0xFF
        val >>= 8
    if neg:
        buf[7] |= 0x80
    return bytes(buf)


def parse_zip_spans(apk_path: Path) -> Tuple[bytes, Dict[str, Tuple[int, int, int, int]]]:
    """Returns (raw_bytes, {filename: (data_start, data_end, compress_type, compress_size)})."""
    data = apk_path.read_bytes()
    spans: Dict[str, Tuple[int, int, int, int]] = {}
    with zipfile.ZipFile(apk_path, "r") as zf:
        for info in zf.infolist():
            off = info.header_offset
            sig, _ver, _flag, comp, _mt, _md, _crc, csz, _usz, flen, elen = struct.unpack_from(
                "<IHHHHHIIIHH", data, off
            )
            if sig != 0x04034B50:
                raise ValueError(f"Invalid local file header signature at {off} for {info.filename}")
            dstart = off + 30 + flen + elen
            dend = dstart + info.compress_size
            spans[info.filename] = (dstart, dend, comp, info.compress_size)
    return data, spans


def is_invariant_candidate(name: str, old_dstart: int, first_lib_dstart: int) -> bool:
    """
    Returns True iff `name` is an eligible build-invariant prebuilt asset or native library:
    - Prebuilt `lib/*/*.so` (strictly excluding CMake-compiled `libgaku_native.so`)
    - Prebuilt `assets/*` placed at/after the 16KB-aligned `lib/` barrier (strictly excluding
      `assets/dexopt/*`, which sits before `lib/` and shifts if `version-control-info.textproto`
      or `classes.dex` changes length).
    - Strictly excludes `classes*.dex`, `res/*`, `resources.arsc`, `META-INF/*`, etc.
    """
    if name.startswith("META-INF/") or name.startswith("res/") or name == "resources.arsc":
        return False
    if name.endswith(".dex") and "/" not in name:
        return False
    if name.startswith("lib/") and name.endswith(".so"):
        if name.endswith("/libgaku_native.so"):
            return False
        return True
    if name.startswith("assets/"):
        if name.startswith("assets/dexopt/"):
            return False
        if first_lib_dstart > 0 and old_dstart < first_lib_dstart:
            return False
        return True
    return False


def build_invariant_patch(old_path: Path, new_path: Path, out_patch: Path, verify: bool = True) -> None:
    old_bytes, old_spans = parse_zip_spans(old_path)
    new_bytes, new_spans = parse_zip_spans(new_path)
    expected_new_sha = sha256_bytes(new_bytes)

    lib_starts = [
        dstart
        for name, (dstart, _dend, comp, _csz) in old_spans.items()
        if name.startswith("lib/") and name.endswith(".so") and comp == 0
    ]
    first_lib_dstart = min(lib_starts) if lib_starts else 0

    # Discover all stored uncompressed build-invariant spans with identical raw bytes
    verified_spans: List[Tuple[int, int, int, int, str]] = []
    for name, (os_, oe, ocomp, ocsz) in old_spans.items():
        if ocomp != 0 or ocsz == 0:
            continue
        if not is_invariant_candidate(name, os_, first_lib_dstart):
            continue
        new_entry = new_spans.get(name)
        if not new_entry:
            continue
        ns, ne, ncomp, ncsz = new_entry
        if ncomp != 0 or ncsz != ocsz:
            continue
        if old_bytes[os_:oe] != new_bytes[ns:ne]:
            continue
        verified_spans.append((ns, ne, os_, oe, name))

    if not verified_spans:
        raise RuntimeError("No build-invariant uncompressed spans found between old and new APKs.")

    verified_spans.sort(key=lambda t: t[0])
    for i in range(1, len(verified_spans)):
        if verified_spans[i - 1][1] > verified_spans[i][0]:
            raise RuntimeError(f"Overlapping target spans: {verified_spans[i - 1][4]} and {verified_spans[i][4]}")

    total_copied = sum(ne - ns for ns, ne, _, _, _ in verified_spans)
    total_extra = len(new_bytes) - total_copied
    max_old_end = max(oe for _, _, _, oe, _ in verified_spans)

    print(f"Old APK: {old_path.name} ({len(old_bytes):,} B)")
    print(f"New APK: {new_path.name} ({len(new_bytes):,} B, SHA-256={expected_new_sha})")
    print(
        f"Selected {len(verified_spans)} build-invariant spans "
        f"(old range [{min(os_ for _, _, os_, _, _ in verified_spans):,}..{max_old_end:,}]): "
        f"copied={total_copied:,} B ({total_copied * 100.0 / len(new_bytes):.2f}%), "
        f"extra={total_extra:,} B ({total_extra * 100.0 / len(new_bytes):.2f}%)"
    )

    ctrl_buf = io.BytesIO()
    extra_buf = io.BytesIO()
    diff_compressor = bz2.BZ2Compressor(9)
    diff_chunks: List[bytes] = []
    zero_block = bytes(1024 * 1024)

    def write_zero_diff(n: int) -> None:
        rem = n
        while rem > 0:
            c = min(rem, len(zero_block))
            out = diff_compressor.compress(zero_block[:c])
            if out:
                diff_chunks.append(out)
            rem -= c

    old_pos = 0
    new_pos = 0

    for idx, (ns, ne, os_, oe, _name) in enumerate(verified_spans):
        gap_len = ns - new_pos
        seek_z = os_ - old_pos
        if gap_len > 0 or seek_z != 0:
            ctrl_buf.write(write_off_t(0))
            ctrl_buf.write(write_off_t(gap_len))
            ctrl_buf.write(write_off_t(seek_z))
            if gap_len > 0:
                extra_buf.write(new_bytes[new_pos:ns])
            new_pos = ns
            old_pos = os_

        span_len = ne - ns
        if idx == len(verified_spans) - 1:
            tail_len = len(new_bytes) - ne
            ctrl_buf.write(write_off_t(span_len))
            ctrl_buf.write(write_off_t(tail_len))
            ctrl_buf.write(write_off_t(0))
            write_zero_diff(span_len)
            if tail_len > 0:
                extra_buf.write(new_bytes[ne:])
            old_pos += span_len
            new_pos = len(new_bytes)
        else:
            ctrl_buf.write(write_off_t(span_len))
            ctrl_buf.write(write_off_t(0))
            ctrl_buf.write(write_off_t(0))
            write_zero_diff(span_len)
            old_pos += span_len
            new_pos = ne

    assert new_pos == len(new_bytes)

    diff_chunks.append(diff_compressor.flush())
    diff_compressed = b"".join(diff_chunks)
    ctrl_compressed = bz2.compress(ctrl_buf.getvalue(), compresslevel=9)
    extra_compressed = bz2.compress(extra_buf.getvalue(), compresslevel=9)

    header = bytearray(HEADER_SIZE)
    header[0:8] = BSDIFF40_MAGIC
    header[8:16] = write_off_t(len(ctrl_compressed))
    header[16:24] = write_off_t(len(diff_compressed))
    header[24:32] = write_off_t(len(new_bytes))

    out_patch.parent.mkdir(parents=True, exist_ok=True)
    with open(out_patch, "wb") as f:
        f.write(header)
        f.write(ctrl_compressed)
        f.write(diff_compressed)
        f.write(extra_compressed)

    patch_size = out_patch.stat().st_size
    patch_sha = sha256_file(out_patch)
    savings = (1.0 - patch_size / len(new_bytes)) * 100.0
    print(
        f"✓ Wrote {out_patch} ({patch_size:,} B = {patch_size / (1024 * 1024):.2f} MiB, "
        f"{savings:.1f}% reduction; ctrl={len(ctrl_compressed)} B, diff={len(diff_compressed)} B, "
        f"extra={len(extra_compressed):,} B)"
    )
    print(f"✓ Patch SHA-256: {patch_sha}")

    if verify:
        verify_patch(old_path, old_bytes, verified_spans, out_patch, expected_new_sha)


def verify_patch(
    old_path: Path,
    old_bytes: bytes,
    verified_spans: List[Tuple[int, int, int, int, str]],
    patch_path: Path,
    expected_new_sha: str,
) -> None:
    bspatch_bin = shutil.which("bspatch")
    if not bspatch_bin:
        raise RuntimeError("System `bspatch` CLI is required for verification but was not found on PATH.")

    bspatch_py = Path(__file__).resolve().parent / "bspatch.py"
    if not bspatch_py.is_file():
        raise RuntimeError(f"Expected tools/bspatch.py at {bspatch_py}")

    max_old_end = max(oe for _, _, _, oe, _ in verified_spans)
    trim_len = len(old_bytes) - 9 if len(old_bytes) - 9 >= max_old_end else max_old_end

    with tempfile.TemporaryDirectory(prefix="inv_patch_verify_") as td:
        td_path = Path(td)
        mutated_path = td_path / "mutated_base.apk"
        mut = bytearray(old_bytes[:trim_len])
        keep_intervals = sorted((os_, oe) for _, _, os_, oe, _ in verified_spans)
        cursor = 0
        for ks, ke in keep_intervals:
            if ks > cursor:
                mut[cursor:ks] = os.urandom(ks - cursor)
            cursor = ke
        if cursor < len(mut):
            mut[cursor:] = os.urandom(len(mut) - cursor)
        mutated_path.write_bytes(mut)

        for label, base in [
            (f"original base ({len(old_bytes):,} B)", old_path),
            (f"mutated/trimmed synthetic base ({len(mut):,} B)", mutated_path),
        ]:
            out_c = td_path / "out_c.apk"
            out_py = td_path / "out_py.apk"

            subprocess.run([bspatch_bin, str(base), str(out_c), str(patch_path)], check=True)
            sha_c = sha256_file(out_c)
            if sha_c != expected_new_sha:
                raise RuntimeError(f"bspatch verification failed on {label}: {sha_c} != {expected_new_sha}")

            subprocess.run(
                [sys.executable, str(bspatch_py), str(base), str(out_py), str(patch_path)],
                check=True,
                stdout=subprocess.DEVNULL,
            )
            sha_py = sha256_file(out_py)
            if sha_py != expected_new_sha:
                raise RuntimeError(f"bspatch.py verification failed on {label}: {sha_py} != {expected_new_sha}")

            print(f"  ✓ Verified [{label}]: bspatch & bspatch.py -> {sha_c[:12]}... (exact match)")


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Generate a build-invariant BSDIFF40 delta patch between two Gaku-redone APKs."
    )
    parser.add_argument("--old", type=Path, required=True, help="Baseline/old release APK path")
    parser.add_argument("--new", type=Path, required=True, help="Target/new release APK path")
    parser.add_argument("--out", type=Path, required=True, help="Output .patch file path")
    parser.add_argument("--no-verify", action="store_true", help="Skip cryptographic self-verification")
    args = parser.parse_args()

    build_invariant_patch(args.old, args.new, args.out, verify=not args.no_verify)


if __name__ == "__main__":
    main()
