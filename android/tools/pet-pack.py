#!/usr/bin/env python3
"""
T20-03: Green-screen video / frame sequence to transparent animated WebP & pet pack builder.
Enforces size budgets: low-res single action <= 600 KB, total pack <= 8 MB; HD pack <= 60 MB.
"""
import argparse
import json
import os
import subprocess
import sys
from pathlib import Path

MAX_LOW_ACTION_BYTES = 600 * 1024
MAX_LOW_PACK_BYTES = 8 * 1024 * 1024
MAX_HD_PACK_BYTES = 60 * 1024 * 1024


def convert_video_to_webp(input_mp4: Path, output_webp: Path, hd: bool = False) -> None:
    fps = 24 if hd else 15
    height = 720 if hd else 360
    quality = 75
    similarity = 0.12

    while quality >= 55:
        vf = f"chromakey=0x00FF00:{similarity:.2f}:0.08,despill=type=green,fps={fps},scale=-2:{height}"
        cmd = [
            "ffmpeg", "-y", "-i", str(input_mp4),
            "-vf", vf,
            "-c:v", "libwebp_anim",
            "-pix_fmt", "yuva420p",
            "-lossless", "0",
            "-quality", str(quality),
            "-loop", "0", "-an",
            str(output_webp)
        ]
        res = subprocess.run(cmd, capture_output=True, text=True)
        if res.returncode != 0:
            raise RuntimeError(f"ffmpeg failed: {res.stderr}")
        if hd or output_webp.stat().st_size <= MAX_LOW_ACTION_BYTES:
            return
        quality -= 5

    if not hd and output_webp.stat().st_size > MAX_LOW_ACTION_BYTES:
        raise ValueError(f"Action {output_webp.name} exceeds 600 KB ({output_webp.stat().st_size} bytes)")


def validate_pack(pack_dir: Path, hd: bool = False) -> dict:
    manifest_path = pack_dir / "manifest.json"
    if not manifest_path.is_file():
        raise FileNotFoundError(f"Missing manifest.json in {pack_dir}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    total_bytes = 0
    for name, spec in manifest.get("actions", {}).items():
        rel = spec.get("file", "")
        if ".." in rel or rel.startswith("/") or rel.startswith("\\"):
            raise ValueError(f"Unsafe path in manifest action {name}: {rel}")
        fpath = pack_dir / rel
        if not fpath.is_file():
            raise FileNotFoundError(f"Missing action file for {name}: {fpath}")
        sz = fpath.stat().st_size
        if not hd and sz > MAX_LOW_ACTION_BYTES:
            raise ValueError(f"Action {name} exceeds 600 KB limit: {sz} bytes")
        total_bytes += sz

    limit = MAX_HD_PACK_BYTES if hd else MAX_LOW_PACK_BYTES
    if total_bytes > limit:
        raise ValueError(f"Pack {pack_dir.name} exceeds size budget ({total_bytes} > {limit})")
    return {"id": manifest.get("id"), "actions": len(manifest.get("actions", {})), "total_bytes": total_bytes}


def main() -> int:
    parser = argparse.ArgumentParser(description="Build or validate Pangdu Pet Pack")
    parser.add_argument("--validate", type=Path, help="Validate an existing pet pack directory")
    parser.add_argument("--input", type=Path, help="Input green-screen MP4")
    parser.add_argument("--output", type=Path, help="Output animated WebP")
    parser.add_argument("--hd", action="store_true", help="Use HD profile (720p@24fps)")
    args = parser.parse_args()

    if args.validate:
        report = validate_pack(args.validate, args.hd)
        print(json.dumps(report, ensure_ascii=False))
        return 0
    if args.input and args.output:
        convert_video_to_webp(args.input, args.output, args.hd)
        print(f"Converted {args.input} -> {args.output} ({args.output.stat().st_size} bytes)")
        return 0
    parser.print_help()
    return 1


if __name__ == "__main__":
    sys.exit(main())
