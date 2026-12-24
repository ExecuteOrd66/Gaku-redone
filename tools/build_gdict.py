#!/usr/bin/env python3
"""
Builds Gaku-redone's bundled zero-copy GDK2 dictionary (`core/dictionary/src/main/assets/dict/gaku.gdict`)
from a hydrated SQLite `gaku_dict.db` using the native C++20 `GDict2Builder` in `native/gaku-native/`.

Usage:
    python3 tools/build_gdict.py \
        --input /home/antigravity/ExecuteOrd66/gaku-next/core/dictionary/src/main/assets/dict/gaku_dict.db \
        --output core/dictionary/src/main/assets/dict/gaku.gdict \
        --level 19 --verify
"""

import argparse
import os
import subprocess
import sys
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parent.parent
NATIVE_DIR = REPO_ROOT / "native" / "gaku-native"
COMPILER_DIR = REPO_ROOT / "tools" / "gdict_compiler"
DEFAULT_INPUT = Path("/home/antigravity/ExecuteOrd66/gaku-next/core/dictionary/src/main/assets/dict/gaku_dict.db")
DEFAULT_OUTPUT = REPO_ROOT / "core" / "dictionary" / "src" / "main" / "assets" / "dict" / "gaku.gdict"


def build_compiler(bin_path: Path) -> None:
    bin_path.parent.mkdir(parents=True, exist_ok=True)
    zstd_obj = bin_path.parent / "zstd.o"

    zstd_src = NATIVE_DIR / "third_party" / "zstd" / "zstd.c"
    if not zstd_obj.exists() or zstd_src.stat().st_mtime > zstd_obj.stat().st_mtime:
        print(f"[build_gdict] Compiling vendored zstd -> {zstd_obj}")
        subprocess.run(
            [
                "gcc", "-O3", "-std=c11", "-c", str(zstd_src),
                "-I", str(NATIVE_DIR / "third_party" / "zstd"),
                "-Wno-unused-function", "-Wno-sign-compare", "-Wno-unused-parameter",
                "-o", str(zstd_obj),
            ],
            check=True,
        )

    sources = [
        COMPILER_DIR / "compile_gdict.cpp",
        NATIVE_DIR / "src" / "gdict_builder.cpp",
        NATIVE_DIR / "src" / "gdict_index.cpp",
        NATIVE_DIR / "src" / "jp_lex.cpp",
        NATIVE_DIR / "src" / "yomitan_ast.cpp",
    ]

    needs_rebuild = not bin_path.exists()
    if not needs_rebuild:
        bin_mtime = bin_path.stat().st_mtime
        for src in sources:
            if src.stat().st_mtime > bin_mtime:
                needs_rebuild = True
                break
        for hdr in (NATIVE_DIR / "include" / "gaku_native").glob("*.h"):
            if hdr.stat().st_mtime > bin_mtime:
                needs_rebuild = True
                break

    if needs_rebuild:
        print(f"[build_gdict] Compiling host GDK2 compiler -> {bin_path}")
        cmd = [
            "g++", "-std=c++20", "-O3", "-fno-exceptions", "-fno-rtti",
            "-Wall", "-Wextra", "-Wno-unused-parameter",
            "-I", str(NATIVE_DIR / "include"),
            "-I", str(NATIVE_DIR / "third_party" / "zstd"),
            *[str(s) for s in sources],
            str(zstd_obj),
            "-lsqlite3", "-lpthread",
            "-o", str(bin_path),
        ]
        subprocess.run(cmd, check=True)


def main() -> int:
    ap = argparse.ArgumentParser(description="Compile gaku_dict.db -> GDK2 gaku.gdict")
    ap.add_argument("--input", type=Path, default=DEFAULT_INPUT, help="Source gaku_dict.db path")
    ap.add_argument("--output", type=Path, default=DEFAULT_OUTPUT, help="Output gaku.gdict path")
    ap.add_argument("--level", type=int, default=19, help="Zstd compression level (1..19, default 19)")
    ap.add_argument("--compressed-keys", action="store_true", help="Use 4 KB Zstd key buckets instead of fast mmap FC16")
    ap.add_argument("--verify", action="store_true", help="Run 100% parity verification & latency benchmark after emit")
    args = ap.parse_args()

    if not args.input.is_file():
        print(f"ERROR: input SQLite database not found: {args.input}", file=sys.stderr)
        return 1

    args.output.parent.mkdir(parents=True, exist_ok=True)
    bin_path = COMPILER_DIR / "build" / "compile_gdict"
    build_compiler(bin_path)

    cmd = [
        str(bin_path),
        "--input", str(args.input),
        "--output", str(args.output),
        "--level", str(args.level),
    ]
    if args.compressed_keys:
        cmd.append("--compressed-keys")
    if args.verify:
        cmd.append("--verify")

    print(f"[build_gdict] Running: {' '.join(cmd)}")
    res = subprocess.run(cmd)
    return res.returncode


if __name__ == "__main__":
    raise SystemExit(main())
