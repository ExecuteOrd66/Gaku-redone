#!/usr/bin/env python3
"""
Builds Gaku-redone's bundled zero-copy GSD1 compact Sudachi dictionary
(`core/dictionary/src/main/assets/sudachi/system_compact.gsd`) from SudachiDict small
and verifies 126-sentence Mode A/B/C + Jiten-merge parity and latency.

Usage:
    python3 tools/sudachi_compressor/build_compact_sudachi.py
"""

import argparse
import hashlib
import shutil
import sqlite3
import subprocess
import sys
import urllib.request
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
COMPRESSOR_DIR = Path(__file__).resolve().parent
WORK_DIR = Path("/tmp/sudachi_work")
DEFAULT_JMDICT_DB = Path("/home/antigravity/ExecuteOrd66/gaku-next/core/dictionary/src/main/assets/dict/gaku_dict.db")
DEFAULT_OUTPUT = REPO_ROOT / "core" / "dictionary" / "src" / "main" / "assets" / "sudachi" / "system_compact.gsd"

SUDACHI_URL = "https://github.com/WorksApplications/SudachiDict/releases/download/v20261015/sudachi-dictionary-20261015-small.zip"
SUDACHI_SHA256 = "91134373add92680278281b64bd92952faf2a685c8d05db7e727d0f9ffbd09f5"


def ensure_system_small_dic(dic_path: Path) -> None:
    if dic_path.is_file():
        return
    WORK_DIR.mkdir(parents=True, exist_ok=True)
    zip_path = WORK_DIR / "sudachi-dictionary-20261015-small.zip"
    if not zip_path.is_file():
        print(f"Downloading {SUDACHI_URL} -> {zip_path}")
        urllib.request.urlretrieve(SUDACHI_URL, zip_path)
    sha = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    if sha != SUDACHI_SHA256:
        raise RuntimeError(f"SHA-256 mismatch: expected {SUDACHI_SHA256}, got {sha}")
    with zipfile.ZipFile(zip_path) as zf:
        for name in zf.namelist():
            if name.endswith("system_small.dic"):
                with zf.open(name) as src, open(dic_path, "wb") as dst:
                    shutil.copyfileobj(src, dst)
                break
    if not dic_path.is_file():
        raise RuntimeError("system_small.dic missing from archive")


def export_jmdict_terms(db_path: Path, out_txt: Path) -> None:
    if out_txt.is_file() and out_txt.stat().st_mtime >= db_path.stat().st_mtime:
        return
    con = sqlite3.connect(db_path)
    with open(out_txt, "w", encoding="utf-8") as f:
        for (t,) in con.execute("SELECT DISTINCT text FROM form"):
            if t:
                f.write(t + "\n")
    con.close()


def main() -> int:
    ap = argparse.ArgumentParser(description="Compile Sudachi system_small.dic -> GSD1 system_compact.gsd")
    ap.add_argument("--input", type=Path, default=WORK_DIR / "system_small.dic")
    ap.add_argument("--jmdict-db", type=Path, default=DEFAULT_JMDICT_DB)
    ap.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    ap.add_argument("--level", type=int, default=19)
    ap.add_argument("--no-prune", action="store_true")
    ap.add_argument("--no-verify", action="store_true")
    args = ap.parse_args()

    ensure_system_small_dic(args.input)

    subprocess.run(
        ["cargo", "build", "--release", "--manifest-path", str(COMPRESSOR_DIR / "Cargo.toml")],
        check=True,
    )
    bin_path = COMPRESSOR_DIR / "target" / "release" / "sudachi-compressor"

    cmd = [
        str(bin_path),
        "--input", str(args.input),
        "--output", str(args.output),
        "--conn-block-rows", "64",
        "--level", str(args.level),
        "--sentences", str(REPO_ROOT / "tools" / "tokenizer_sentences.txt"),
    ]
    if not args.no_prune and args.jmdict_db.is_file():
        terms_txt = WORK_DIR / "jmdict_terms.txt"
        export_jmdict_terms(args.jmdict_db, terms_txt)
        cmd += ["--jmdict-terms", str(terms_txt), "--prune-smart"]
    if args.no_verify:
        cmd.append("--no-verify")

    subprocess.run(cmd, check=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
