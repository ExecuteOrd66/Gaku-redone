#!/usr/bin/env python3
"""
tools/make_delta_patch.py

Generates BSDIFF40 delta patch files (.patch) between consecutive Gaku-redone release APKs
and outputs GitHub Releases / Obtainium compatible release metadata and update-manifest.json.

Usage:
    # Single pair:
    python3 tools/make_delta_patch.py --old-apk dist/Gaku-v3.0.0-alpha1-arm64-v8a.apk \
                                      --new-apk dist/Gaku-v3.0.0-alpha2-arm64-v8a.apk \
                                      --out-patch dist/Gaku-v3.0.0-alpha2-from-v3.0.0-alpha1-arm64-v8a.patch

    # Batch directory mode (matches ABIs and flavors across release dirs):
    python3 tools/make_delta_patch.py --old-dir release-v3.0.0-alpha1/ \
                                      --new-dir release-v3.0.0-alpha2/ \
                                      --out-dir release-v3.0.0-alpha2/ \
                                      --generate-manifest

    # Verify a patch:
    python3 tools/make_delta_patch.py --verify --old-apk base.apk --new-apk target.apk --patch patch.patch
"""

import argparse
import bz2
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Dict, List, Optional, Tuple

BSDIFF40_MAGIC = b"BSDIFF40"
HEADER_SIZE = 32


def sha256_file(filepath: Path) -> str:
    """Computes hex SHA-256 checksum of a file."""
    h = hashlib.sha256()
    with open(filepath, "rb") as f:
        while chunk := f.read(64 * 1024):
            h.update(chunk)
    return h.hexdigest()


def write_off_t(val: int) -> bytes:
    """Encodes a 64-bit signed integer using bsdiff sign-magnitude little-endian encoding."""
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


def read_off_t(buf: bytes, offset: int = 0) -> int:
    """Decodes a 64-bit signed integer using bsdiff sign-magnitude little-endian encoding."""
    b = buf[offset : offset + 8]
    val = b[7] & 0x7F
    for i in range(6, -1, -1):
        val = (val << 8) | b[i]
    if b[7] & 0x80:
        val = -val
    return val


def run_system_bsdiff(old_path: Path, new_path: Path, patch_path: Path) -> bool:
    """Runs system bsdiff CLI if installed."""
    bsdiff_bin = shutil.which("bsdiff")
    if not bsdiff_bin:
        return False
    try:
        res = subprocess.run(
            [bsdiff_bin, str(old_path), str(new_path), str(patch_path)],
            check=True,
            capture_output=True,
            text=True,
        )
        return patch_path.exists() and patch_path.stat().st_size >= HEADER_SIZE
    except (subprocess.CalledProcessError, FileNotFoundError):
        return False


def pure_python_bsdiff(old_bytes: bytes, new_bytes: bytes, patch_path: Path) -> None:
    """Fallback pure-Python BSDIFF40 generator using difflib matching blocks."""
    from difflib import SequenceMatcher

    sm = SequenceMatcher(None, old_bytes, new_bytes, autojunk=False)
    blocks = sm.get_matching_blocks()

    ctrl_records = []
    diff_stream = io.BytesIO()
    extra_stream = io.BytesIO()

    old_pos = 0
    new_pos = 0

    for match in blocks:
        ai, bi, size = match.a, match.b, match.size

        # Unmatched in new_bytes is extra data
        extra_len = bi - new_pos
        if extra_len > 0:
            extra_data = new_bytes[new_pos:bi]
            extra_stream.write(extra_data)

        # Match data is diff data
        diff_len = size
        if diff_len > 0:
            old_chunk = old_bytes[ai : ai + size]
            new_chunk = new_bytes[bi : bi + size]
            diff_bytes = bytes((nb - ob) & 0xFF for ob, nb in zip(old_chunk, new_chunk))
            diff_stream.write(diff_bytes)

        x = diff_len
        y = extra_len
        z = ai - (old_pos + x)

        if x > 0 or y > 0 or z != 0:
            ctrl_records.append((x, y, z))

        old_pos = ai + size
        new_pos = bi + size

    # Build control block
    ctrl_buf = io.BytesIO()
    for x, y, z in ctrl_records:
        ctrl_buf.write(write_off_t(x))
        ctrl_buf.write(write_off_t(y))
        ctrl_buf.write(write_off_t(z))

    ctrl_compressed = bz2.compress(ctrl_buf.getvalue(), compresslevel=9)
    diff_compressed = bz2.compress(diff_stream.getvalue(), compresslevel=9)
    extra_compressed = bz2.compress(extra_stream.getvalue(), compresslevel=9)

    header = bytearray(HEADER_SIZE)
    header[0:8] = BSDIFF40_MAGIC
    header[8:16] = write_off_t(len(ctrl_compressed))
    header[16:24] = write_off_t(len(diff_compressed))
    header[24:32] = write_off_t(len(new_bytes))

    with open(patch_path, "wb") as f:
        f.write(header)
        f.write(ctrl_compressed)
        f.write(diff_compressed)
        f.write(extra_compressed)


def apply_bspatch(old_path: Path, patch_path: Path, out_path: Path) -> None:
    """Applies a BSDIFF40 patch to reconstruct the new file."""
    bspatch_bin = shutil.which("bspatch")
    if bspatch_bin:
        subprocess.run([bspatch_bin, str(old_path), str(out_path), str(patch_path)], check=True)
        return

    with open(patch_path, "rb") as f:
        header = f.read(HEADER_SIZE)
        if header[:8] != BSDIFF40_MAGIC:
            raise ValueError(f"Invalid patch magic: {header[:8]}")
        ctrl_len = read_off_t(header, 8)
        diff_len = read_off_t(header, 16)
        new_size = read_off_t(header, 24)

        ctrl_raw = bz2.decompress(f.read(ctrl_len))
        diff_raw = bz2.decompress(f.read(diff_len))
        extra_raw = bz2.decompress(f.read())

    with open(old_path, "rb") as old_f, open(out_path, "wb") as out_f:
        ctrl_stream = io.BytesIO(ctrl_raw)
        diff_stream = io.BytesIO(diff_raw)
        extra_stream = io.BytesIO(extra_raw)

        old_pos = 0
        written = 0

        while written < new_size:
            cb = ctrl_stream.read(24)
            if not cb:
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


def generate_delta_patch(
    old_apk: Path,
    new_apk: Path,
    out_patch: Path,
    verify: bool = True,
) -> Tuple[int, int, int]:
    """
    Generates a BSDIFF40 patch file from old_apk to new_apk.
    Returns (old_size, new_size, patch_size).
    """
    old_size = old_apk.stat().st_size
    new_size = new_apk.stat().st_size

    out_patch.parent.mkdir(parents=True, exist_ok=True)

    print(f"Generating patch: {old_apk.name} -> {new_apk.name}")
    used_system = run_system_bsdiff(old_apk, new_apk, out_patch)
    if not used_system:
        print("  System bsdiff not found or failed; using pure Python fallback...")
        pure_python_bsdiff(old_apk.read_bytes(), new_apk.read_bytes(), out_patch)

    patch_size = out_patch.stat().st_size
    savings_pct = (1.0 - (patch_size / new_size)) * 100.0 if new_size > 0 else 0.0

    print(f"  ✓ Patch created: {out_patch.name} ({patch_size / (1024*1024):.2f} MB)")
    print(f"  ⚡ Savings: {savings_pct:.1f}% bandwidth reduction vs full {new_size / (1024*1024):.2f} MB APK")

    if verify:
        temp_verify = out_patch.with_suffix(".verify_tmp.apk")
        try:
            apply_bspatch(old_apk, out_patch, temp_verify)
            expected_hash = sha256_file(new_apk)
            actual_hash = sha256_file(temp_verify)
            if expected_hash != actual_hash:
                raise ValueError(f"Verification hash mismatch!\nExpected: {expected_hash}\nActual:   {actual_hash}")
            print("  ✓ Verification passed: byte-for-byte SHA-256 matches target APK!")
        finally:
            if temp_verify.exists():
                temp_verify.unlink()

    return old_size, new_size, patch_size


def extract_abi_and_flavor(filename: str) -> Tuple[str, str]:
    """
    Extracts ABI and flavor from an APK name.
    Examples:
        Gaku-v3.0.0-alpha2-arm64-v8a.apk -> ("arm64-v8a", "standard")
        Gaku-v3.0.0-alpha2-huawei-arm64-v8a.apk -> ("arm64-v8a", "huawei")
        gaku-redone-standard-universal.apk -> ("universal", "standard")
    """
    fn = filename.lower()
    flavor = "huawei" if "huawei" in fn else "standard"
    if "arm64-v8a" in fn or "arm64" in fn:
        abi = "arm64-v8a"
    elif "armeabi-v7a" in fn or "v7a" in fn:
        abi = "armeabi-v7a"
    elif "x86_64" in fn:
        abi = "x86_64"
    else:
        abi = "universal"
    return abi, flavor


def detect_version_code(fallback: int = 2070) -> int:
    """Auto-parses versionCode from app/build.gradle.kts and multiplies by 10."""
    candidates = [
        Path("app/build.gradle.kts"),
        Path(__file__).resolve().parent.parent / "app" / "build.gradle.kts",
    ]
    for gradle_path in candidates:
        if gradle_path.is_file():
            try:
                content = gradle_path.read_text(encoding="utf-8")
                match = re.search(r"versionCode\s*=\s*(\d+)", content)
                if match:
                    return int(match.group(1)) * 10
            except OSError:
                continue
    return fallback


def batch_generate_patches(
    old_dir: Path,
    new_dir: Path,
    out_dir: Path,
    repo: str = "ExecuteOrd66/Gaku-redone",
    tag_name: str = "v3.0.0-alpha2",
    version_code: Optional[int] = None,
) -> Dict:
    """
    Discovers matching APKs in old_dir and new_dir, generates delta patches,
    and returns a manifest dictionary.
    """
    old_apks = list(old_dir.glob("*.apk"))
    new_apks = list(new_dir.glob("*.apk"))

    old_map = {}
    for apk in old_apks:
        abi, flavor = extract_abi_and_flavor(apk.name)
        old_map.setdefault((flavor, abi), []).append(apk)

    manifest_packages = []
    sha256_lines = []

    clean_version = tag_name.removeprefix("v").split("-huawei")[0]

    for new_apk in sorted(new_apks, key=lambda p: p.name):
        abi, flavor = extract_abi_and_flavor(new_apk.name)
        new_sha = sha256_file(new_apk)
        new_size = new_apk.stat().st_size
        sha256_lines.append(f"{new_sha}  {new_apk.name}")

        patches = []
        old_matches = old_map.get((flavor, abi), [])
        for old_match in old_matches:
            old_version_match = re.search(r"v?(\d+\.\d+\.\d+(?:-[a-zA-Z0-9]+)?)", old_match.name)
            old_ver_str = old_version_match.group(1) if old_version_match else "base"
            clean_ver = old_ver_str.split("-arm")[0].split("-x86")[0].split("-uni")[0].split("-huawei")[0]

            patch_name = f"Gaku-{tag_name}-from-{clean_ver}-{flavor + '-' if flavor != 'standard' else ''}{abi}.patch"
            out_patch = out_dir / patch_name

            generate_delta_patch(old_match, new_apk, out_patch, verify=True)
            patch_sha = sha256_file(out_patch)
            patch_size = out_patch.stat().st_size
            sha256_lines.append(f"{patch_sha}  {patch_name}")

            patches.append(
                {
                    "fromVersion": clean_ver,
                    "fromSha256": sha256_file(old_match),
                    "patchName": patch_name,
                    "patchUrl": f"https://github.com/{repo}/releases/download/{tag_name}/{patch_name}",
                    "patchSha256": patch_sha,
                    "patchSizeBytes": patch_size,
                }
            )
            if not clean_ver.startswith("v"):
                patches.append(
                    {
                        "fromVersion": "v" + clean_ver,
                        "fromSha256": sha256_file(old_match),
                        "patchName": patch_name,
                        "patchUrl": f"https://github.com/{repo}/releases/download/{tag_name}/{patch_name}",
                        "patchSha256": patch_sha,
                        "patchSizeBytes": patch_size,
                    }
                )

        manifest_packages.append(
            {
                "flavor": flavor,
                "abi": abi,
                "apkName": new_apk.name,
                "apkUrl": f"https://github.com/{repo}/releases/download/{tag_name}/{new_apk.name}",
                "apkSha256": new_sha,
                "apkSizeBytes": new_size,
                "patches": patches,
            }
        )

    resolved_version_code = version_code if version_code is not None else detect_version_code()

    manifest = {
        "versionName": clean_version,
        "versionCode": resolved_version_code,
        "releaseNotes": "Zero-GMS, LiteRT 2.5.0 + Huawei Kirin DaVinci NPU, in-app bsdiff delta updates & Obtainium support.",
        "releaseUrl": f"https://github.com/{repo}/releases/tag/{tag_name}",
        "packages": manifest_packages,
    }

    manifest_path = out_dir / "update-manifest.json"
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
    print(f"\n✓ Generated update manifest: {manifest_path}")

    sums_path = out_dir / "SHA256SUMS.txt"
    with open(sums_path, "w", encoding="utf-8") as f:
        f.write("\n".join(sha256_lines) + "\n")
    print(f"✓ Generated SHA256SUMS: {sums_path}")

    return manifest


def main():
    parser = argparse.ArgumentParser(
        description="Gaku-redone BSDIFF delta patch generator and Obtainium release tool",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--old-apk", type=Path, help="Base/old APK file")
    parser.add_argument("--new-apk", type=Path, help="Target/new APK file")
    parser.add_argument("--out-patch", type=Path, help="Output .patch destination")
    parser.add_argument("--old-dir", type=Path, help="Directory containing baseline APKs")
    parser.add_argument("--new-dir", type=Path, help="Directory containing new release APKs")
    parser.add_argument("--out-dir", type=Path, default=Path("dist"), help="Output directory for patches and manifest")
    parser.add_argument("--tag", type=str, default="v3.0.0-alpha2", help="GitHub Release tag name")
    parser.add_argument("--repo", type=str, default="ExecuteOrd66/Gaku-redone", help="GitHub owner/repo")
    parser.add_argument(
        "--version-code",
        type=int,
        default=None,
        help="Manifest versionCode (defaults to app/build.gradle.kts versionCode * 10, fallback 2070)",
    )
    parser.add_argument("--no-verify", action="store_true", help="Skip byte-for-byte reconstruction verification")
    parser.add_argument("--verify-only", action="store_true", help="Verify patch application against target")
    parser.add_argument(
        "--patch", type=Path, help="Patch file for --verify-only mode"
    )

    args = parser.parse_args()

    if args.verify_only:
        if not (args.old_apk and args.new_apk and args.patch):
            sys.exit("Error: --verify-only requires --old-apk, --new-apk, and --patch")
        temp_out = Path("verify_out.tmp.apk")
        try:
            apply_bspatch(args.old_apk, args.patch, temp_out)
            exp = sha256_file(args.new_apk)
            act = sha256_file(temp_out)
            if exp == act:
                print(f"✓ Patch verified successfully! Target SHA-256: {act}")
            else:
                sys.exit(f"✗ Verification failed! Expected: {exp}, Actual: {act}")
        finally:
            if temp_out.exists():
                temp_out.unlink()
        return

    if args.old_dir and args.new_dir:
        batch_generate_patches(
            args.old_dir,
            args.new_dir,
            args.out_dir,
            repo=args.repo,
            tag_name=args.tag,
            version_code=args.version_code,
        )
        return

    if args.old_apk and args.new_apk:
        out_patch = args.out_patch
        if not out_patch:
            out_patch = Path(f"{args.new_apk.stem}-from-{args.old_apk.stem}.patch")
        generate_delta_patch(args.old_apk, args.new_apk, out_patch, verify=not args.no_verify)
        return

    parser.print_help()


if __name__ == "__main__":
    main()
