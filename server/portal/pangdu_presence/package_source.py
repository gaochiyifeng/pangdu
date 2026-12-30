"""Build or verify the minimal presence source ZIP without importing the server."""
import argparse
import hashlib
import io
import os
from pathlib import Path
import re
import stat
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[2]
NAME = "pangdu-presence-v0.014-source.zip"
FILES = (
    "LICENSE", "NOTICE", "portal/pangdu_presence/README.md",
    "portal/pangdu_presence/__init__.py", "portal/pangdu_presence/test_presence.py",
    "portal/pangdu_presence/requirements.txt", "portal/pangdu_presence/requirements-dev.txt",
)


def checked(path, directory=False):
    info = path.lstat()
    regular = stat.S_ISREG(info.st_mode) and info.st_nlink == 1
    if ((not stat.S_ISDIR(info.st_mode) if directory else not regular)
            or getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT):
        raise ValueError(f"Unexpected link or file type: {path.name}")
    return path


def archive(root):
    checked(root, True)
    checked(root / "portal", True)
    checked(root / "portal/pangdu_presence", True)
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_STORED) as bundle:
        for name in FILES:
            data = checked(root / name).read_bytes()
            text = data.decode("utf-8-sig")
            if not text or "\x00" in text or "PRIVATE KEY-----" in text or re.search(r"\b[0-9a-fA-F]{64}\b", text):
                raise ValueError("Unexpected binary or key material in " + name)
            if "/requirements" in name:
                for line in text.splitlines():
                    if not line or line.startswith("#") or (name.endswith("-dev.txt") and line == "-r requirements.txt"):
                        continue
                    if not re.fullmatch(r"[\w.-]+==\d+(?:\.\d+)+", line):
                        raise ValueError("Expected an exact dependency version in " + name)
            entry = zipfile.ZipInfo(name, (2026, 12, 14, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            bundle.writestr(entry, data)
    return output.getvalue()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "交付")
    parser.add_argument("--verify", action="store_true", help="Compare the archive and checksum with current sources")
    args = parser.parse_args()
    data = archive(ROOT)
    digest = hashlib.sha256(data).hexdigest()
    assets = {NAME: data, NAME + ".sha256": f"{digest}  {NAME}\n".encode("ascii")}
    if not args.verify:
        args.output.mkdir(parents=True, exist_ok=True)
    checked(args.output, True)
    if not args.verify:
        if any(os.path.lexists(args.output / name) for name in assets):
            raise ValueError("Output exists. Use --verify or specify a fresh --output directory.")
        for name, contents in assets.items():
            with (args.output / name).open("xb") as stream:
                stream.write(contents)
    for name, expected in assets.items():
        artifact = checked(args.output / name)
        if artifact.stat().st_size != len(expected) or artifact.read_bytes() != expected:
            raise ValueError("Delivery differs from current source: " + name)
    if archive(ROOT) != data:
        raise ValueError("Source changed during packaging; verify again with a stable source tree")
    print(f"{digest}  {NAME} ({len(data)} bytes, {len(FILES)} files)")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as error:
        sys.exit(str(error))
