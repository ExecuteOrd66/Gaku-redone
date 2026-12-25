#!/usr/bin/env python3
"""
tools/bspatch.py

Lightweight, dependency-free standalone BSDIFF40 patch applier.
Requires only Python 3 standard library (bz2, io, sys).

Usage:
    python3 tools/bspatch.py <old_apk> <new_apk> <patch_file>
"""

import bz2
import io
import os
import sys

BSDIFF40_MAGIC = b"BSDIFF40"
HEADER_SIZE = 32


def read_off_t(buf: bytes, offset: int = 0) -> int:
    """Decodes a 64-bit signed integer using bsdiff sign-magnitude little-endian encoding."""
    b = buf[offset : offset + 8]
    val = b[7] & 0x7F
    for i in range(6, -1, -1):
        val = (val << 8) | b[i]
    if b[7] & 0x80:
        val = -val
    return val


def main():
    if len(sys.argv) != 4:
        print(f"Usage: {sys.argv[0]} <oldfile> <newfile> <patchfile>")
        sys.exit(1)

    old_path = sys.argv[1]
    new_path = sys.argv[2]
    patch_path = sys.argv[3]

    if not os.path.exists(old_path):
        print(f"Error: Base file not found: {old_path}")
        sys.exit(1)

    if not os.path.exists(patch_path):
        print(f"Error: Patch file not found: {patch_path}")
        sys.exit(1)

    with open(patch_path, "rb") as f:
        header = f.read(HEADER_SIZE)
        if len(header) < HEADER_SIZE or header[:8] != BSDIFF40_MAGIC:
            print(f"Error: Corrupt patch or invalid magic in {patch_path}")
            sys.exit(1)

        ctrl_len = read_off_t(header, 8)
        diff_len = read_off_t(header, 16)
        new_size = read_off_t(header, 24)

        if ctrl_len < 0 or diff_len < 0 or new_size < 0:
            print("Error: Invalid lengths in patch header")
            sys.exit(1)

        ctrl_raw = bz2.decompress(f.read(ctrl_len))
        diff_raw = bz2.decompress(f.read(diff_len))
        extra_raw = bz2.decompress(f.read())

    with open(old_path, "rb") as old_f, open(new_path, "wb") as out_f:
        ctrl_stream = io.BytesIO(ctrl_raw)
        diff_stream = io.BytesIO(diff_raw)
        extra_stream = io.BytesIO(extra_raw)

        old_pos = 0
        written = 0

        while written < new_size:
            cb = ctrl_stream.read(24)
            if not cb or len(cb) < 24:
                break

            x = read_off_t(cb, 0)
            y = read_off_t(cb, 8)
            z = read_off_t(cb, 16)

            if x > 0:
                old_f.seek(old_pos)
                old_chunk = old_f.read(x)
                diff_chunk = diff_stream.read(x)
                reconstructed = bytes((o + d) & 0xFF for o, d in zip(old_chunk, diff_chunk))
                out_f.write(reconstructed)
                written += x
                old_pos += x

            if y > 0:
                extra_chunk = extra_stream.read(y)
                out_f.write(extra_chunk)
                written += y

            old_pos += z

    print(f"Successfully generated {new_path} ({written} bytes)")


if __name__ == "__main__":
    main()
