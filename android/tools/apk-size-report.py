"""Inspect APK bytes without extracting files or modifying/signing the archive."""
import argparse
import hashlib
import json
from collections import defaultdict
from pathlib import Path
from zipfile import ZipFile


def inspect(path):
    groups = defaultdict(lambda: {"storedBytes": 0, "uncompressedBytes": 0, "files": 0})
    with ZipFile(path) as archive:
        entries = archive.infolist()
        for item in entries:
            name = item.filename
            if name.startswith("lib/"):
                key = "/".join(name.split("/")[:2])
            elif name.startswith("classes") and name.endswith(".dex"):
                key = "dex"
            elif name.startswith("assets/voice/"):
                key = "offline-voice-model"
            else:
                key = name.split("/")[0]
            row = groups[key]
            row["storedBytes"] += item.compress_size
            row["uncompressedBytes"] += item.file_size
            row["files"] += 1
        biggest = [{"name": i.filename, "storedBytes": i.compress_size, "uncompressedBytes": i.file_size}
                   for i in sorted(entries, key=lambda i: -i.compress_size)[:15]]
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return {"file": path.name, "sizeBytes": path.stat().st_size, "sha256": digest,
            "groups": dict(sorted(groups.items(), key=lambda i: -i[1]["storedBytes"])), "largestEntries": biggest}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    result = inspect(args.apk)
    if args.baseline:
        result["baseline"] = inspect(args.baseline)
        before = result["baseline"]["sizeBytes"]
        result["savedBytes"] = before - result["sizeBytes"]
        result["reductionPercent"] = round(result["savedBytes"] * 100 / before, 2)
    if args.output:
        args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({k: v for k, v in result.items() if k not in ("baseline", "largestEntries")}, ensure_ascii=False))
