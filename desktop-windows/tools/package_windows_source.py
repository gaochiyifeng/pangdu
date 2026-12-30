"""Package or verify v0.014 Windows sources offline with Python 3.11+."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[3]
BASE = "pc/pangdu-link/"
STEM = "pangdu-link-v0.014-windows-source"
ARCHIVE, INDEX, CHECKSUM = STEM + ".zip", STEM + ".json", STEM + ".zip.sha256"
MANIFEST = "WINDOWS-SOURCE-MANIFEST.json"

# Required v0.014 inputs. New .cs files must be named by build.ps1, never globbed.
BUILD_INPUTS = """
AgentCatalog.cs AgentFrames.cs AgentHost.cs AgentPanel.cs CliSession.cs ConnectionCard.cs
DesktopConsole.cs DesktopPanel.cs DesktopPreferences.cs DesktopProtocol.cs
DesktopSession.cs DeviceHome.cs FileTransfer.cs FileTransferWindow.cs
LanDiscovery.cs LanDiscoveryPanel.cs LocalInfo.cs PhoneLoginStore.cs PhonePairing.cs PhonePairingPanel.cs PhoneSetup.cs
Program.cs SessionDetails.cs SessionJournal.cs SharedMonitor.cs ShareWindow.cs
TerminalView.cs TerminalWindow.cs UpdatePanel.cs WindowsRelease.cs
tests/AgentChecks.cs tests/Checks.cs tests/Decode.java tests/DesktopChecks.cs
tests/FileTransferChecks.cs tests/Fixture.cs tests/LanDiscoveryChecks.cs
tests/PhoneLoginStoreChecks.cs tests/PhonePairingChecks.cs tests/PhoneSetupChecks.cs tests/TerminalChecks.cs tests/TerminalFixture.cs
tests/UpdateChecks.cs
""".split()
EXTRAS = (
    "build.ps1", "README.md", "INSTALL.txt", "THIRD_PARTY_NOTICES.txt",
    "tests/HostedCliFixture.cs", "tests/DualCliFixture.cs", "tests/InstalledCliFixture.cs",
    "tools/package_windows_source.py", "tools/test_package_windows_source.py", "tools/rebuild-windows.md",
)
DEPENDENCIES = {
    "QRCoder.dll": {"version": "1.6.0/net40", "sha256": "5ae2792c76262943a4e34140bbd64b2aa7d9ed5c5822680c00d9eaa322412680"},
    "core-3.5.3.jar": {"version": "3.5.3", "sha256": "8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82"},
}
PRIVATE = re.compile(
    r"(?im)-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED |DSA )?PRIVATE KEY-----"
    r"|https?://[^/@\s]+:[^/@\s]+@|[a-z]:[\\/]+users[\\/]+[^\\/\s]+[\\/]"
    r"|\b(?:gh[pousr]_[a-z0-9]{35,}|github_pat_[a-z0-9_]{40,}|sk-[a-z0-9_-]{36,})"
    r"""|(?:^|\s)(?:password|api_key|access_token|client_secret)\s*=\s*["'][^"'\r\n]{6,}["']"""
)


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def checked(path, *, directory=False):
    info = path.lstat()
    require(not stat.S_ISLNK(info.st_mode) and
            not getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT,
            f"Links and reparse points are not allowed: {path.name}")
    if directory:
        require(stat.S_ISDIR(info.st_mode), f"Directory required: {path.name}")
    else:
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, f"Standalone file required: {path.name}")
    return path


def read(root, name):
    path = checked(root, directory=True)
    for part in name.split("/")[:-1]:
        path = checked(path / part, directory=True)
    return checked(path / name.split("/")[-1]).read_bytes()


def source_names(build):
    # Parse quoted Join-Path arguments only. Never evaluate a PowerShell expression.
    referenced = re.findall(r"""(?i)\bJoin-Path\s+\$PSScriptRoot\s+['"]([^'"\r\n]+[.](?:cs|java))['"]""", build)
    literals = re.findall(r"""(?i)['"]([^'"\r\n]+[.](?:cs|java))['"]""", build)
    names = [name.replace("\\", "/") for name in referenced]
    require(referenced == literals and set(BUILD_INPUTS) <= set(names),
            "Review the source allowlist against build.ps1")
    require(len({name.casefold() for name in names}) == len(names), "Duplicate build input")
    for name in names:
        require(name == "tests/Decode.java" or re.fullmatch(r"(?:tests/)?[A-Za-z_][A-Za-z0-9_.-]*\.cs", name),
                "Only local C# files and tests/Decode.java can be added to the build")
    return sorted(["LICENSE", "NOTICE"] + [BASE + name for name in (*names, *EXTRAS)])


def snapshot(root):
    sources = {}
    build = read(root, BASE + "build.ps1").decode("utf-8-sig")
    for name in source_names(build):
        data = read(root, name)
        require(data and b"\x00" not in data, "Empty or binary input: " + name)
        text = data.decode("utf-8-sig")
        require(not PRIVATE.search(text), "Potential private content in " + name)
        sources[name] = data
    require(sources[BASE + "build.ps1"].decode("utf-8-sig") == build, "Build script changed during scan")
    require(b'AssemblyInformationalVersion("0.014")' in sources[BASE + "Program.cs"],
            "Unexpected Windows version")
    for field, key in (("QrLibrary", "QRCoder.dll"), ("ZxingJar", "core-3.5.3.jar")):
        expected = DEPENDENCIES[key]["sha256"].upper()
        require('Assert-DependencyHash $' + field + ' "' + expected + '"' in build,
                "Dependency hash changed for " + key)
    return sources


def manifest(sources):
    items = [{"path": name, "sizeBytes": len(data), "sha256": digest(data)}
             for name, data in sorted(sources.items())]
    index = {
        "format": 1, "product": "Pangdu Link", "versionName": "0.014",
        "fileCount": len(items), "sourceBytes": sum(row["sizeBytes"] for row in items),
        "dependenciesNotBundled": DEPENDENCIES, "files": items,
    }
    return (json.dumps(index, ensure_ascii=False, indent=2) + "\n").encode()


def artifacts(sources):
    # Stored entries avoid differences between zlib releases.
    index = manifest(sources)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_STORED) as archive:
        for name, content in [*sorted(sources.items()), (MANIFEST, index)]:
            entry = zipfile.ZipInfo(name, (2026, 12, 14, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, content)
    data = buf.getvalue()
    checksum = f"{digest(data)}  {ARCHIVE}\n".encode("ascii")
    return {ARCHIVE: data, INDEX: index, CHECKSUM: checksum}


def verify(output, expected):
    # Exact archive bytes reject extra names, duplicate entries and changes before extraction.
    for name, data in expected.items():
        path = checked(output / name)
        require(path.stat().st_size == len(data) and read(output, name) == data,
                "Delivery differs from the current source: " + name)


def publish(root, output, sources, expected):
    output.mkdir(parents=True, exist_ok=True)
    checked(output, directory=True)
    for name in expected:
        require(not os.path.lexists(output / name), "Already exists, use --verify or a new --output: " + name)
    with tempfile.TemporaryDirectory(prefix=".windows-source-", dir=output) as tmp:
        stage = Path(tmp)
        for name, data in expected.items():
            (stage / name).write_bytes(data)
        verify(stage, expected)
        require(snapshot(root) == sources, "Source changed while packaging, retry with a stable tree")
        for name in expected:
            # Exclusive creation protects an earlier delivery or concurrent run.
            with (output / name).open("xb") as stream:
                stream.write((stage / name).read_bytes())
    verify(output, expected)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--verify", action="store_true", help="Match ZIP and both sidecars against the current source tree")
    mode.add_argument("--verify-tree", action="store_true", help="Check extracted source against its embedded manifest")
    mode.add_argument("--dry-run", action="store_true", help="List expected digest without writing")
    parser.add_argument("--output", type=Path, default=ROOT / "交付", help="Directory for all three source artifacts")
    args = parser.parse_args(argv)
    sources = snapshot(ROOT)
    result = artifacts(sources)
    if args.verify_tree:
        require(read(ROOT, MANIFEST) == result[INDEX], "Extracted source differs from the embedded manifest")
    elif args.verify:
        verify(args.output, result)
    elif not args.dry_run:
        publish(ROOT, args.output, sources, result)
    print(f"{len(sources)} source files, {len(result[ARCHIVE])} archive bytes")
    print(result[CHECKSUM].decode("ascii").strip())


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as error:
        sys.exit(str(error))
