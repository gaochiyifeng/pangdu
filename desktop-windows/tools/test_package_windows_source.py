"""Exercise real build inputs only through temporary copies. No build or network is needed."""
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import package_windows_source as pkg


class SourceDeliveryTests(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name) / "src"
        self.output = Path(workspace.name) / "out"
        self.files = pkg.source_names(pkg.read(pkg.ROOT, pkg.BASE + "build.ps1").decode("utf-8-sig"))
        for name in self.files:
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(pkg.read(pkg.ROOT, name))
        self.sources = pkg.snapshot(self.root)
        self.expected = pkg.artifacts(self.sources)

    def publish(self):
        pkg.publish(self.root, self.output, self.sources, self.expected)

    def test_rebuild_source_zip_from_extracted_files(self):
        self.publish()
        with zipfile.ZipFile(self.output / pkg.ARCHIVE) as archive:
            self.assertEqual(archive.namelist(), [*self.files, pkg.MANIFEST])
            self.assertIsNone(archive.testzip())
            index = json.loads(archive.read(pkg.MANIFEST))
            self.assertEqual(index["fileCount"], len(self.files))
            for row in index["files"]:
                data = archive.read(row["path"])
                self.assertEqual((len(data), pkg.digest(data)), (row["sizeBytes"], row["sha256"]))
            fresh = self.root.parent / "extracted"
            archive.extractall(fresh)
        with patch.object(pkg, "ROOT", fresh):
            pkg.main(["--verify-tree"])
            pkg.main(["--verify", "--output", str(self.output)])
            (fresh / pkg.MANIFEST).write_bytes(b"{}")
            with self.assertRaises(ValueError):
                pkg.main(["--verify-tree"])

    def test_only_named_inputs(self):
        for name in ("build/history.txt", "private.pem", "personal.cs", "tests/local.json", "../old/app.html"):
            path = self.root / pkg.BASE / name
            path.parent.mkdir(exist_ok=True, parents=True)
            path.write_bytes(b"synthetic sentinel")
        self.assertEqual(self.sources, pkg.snapshot(self.root))
        for name in ("LICENSE", "NOTICE", pkg.BASE + "THIRD_PARTY_NOTICES.txt", pkg.BASE + "tests/Decode.java",
                     pkg.BASE + "DeviceHome.cs", pkg.BASE + "FileTransfer.cs", pkg.BASE + "DesktopSession.cs"):
            self.assertIn(name, self.sources)

    def test_rejects_missing_license_or_input(self):
        for name in ("LICENSE", "NOTICE", pkg.BASE + "THIRD_PARTY_NOTICES.txt", pkg.BASE + "tests/Checks.cs"):
            with self.subTest(name=name):
                path = self.root / name
                path.unlink()
                with self.assertRaises(FileNotFoundError):
                    pkg.snapshot(self.root)
                path.write_bytes(self.sources[name])

    def test_rejects_build_and_dependency_drift(self):
        name = pkg.BASE + "build.ps1"
        source = self.sources[name]
        for new in (source + b'\n(Join-Path $PSScriptRoot "outside/Future.cs")',
                    source + b'\n(Join-Path $PSScriptRoot "../Private.cs")',
                    source + b'\n(Join-Path $PSScriptRoot "tests/*.cs")',
                    source + b'\n(Join-Path $PSScriptRoot "program.cs")',
                    source + b'\n(Join-Path $OtherRoot "Other.cs")',
                    source.replace(b"DeviceHome.cs", b"Other.cs"),
                    source.replace(b"5AE2792C", b"FFFFFFFF")):
            (self.root / name).write_bytes(new)
            with self.assertRaises(ValueError):
                pkg.snapshot(self.root)

    def test_new_source_and_test_must_be_explicit_build_inputs(self):
        local = self.root / pkg.BASE
        with (local / "build.ps1").open("ab") as script:
            script.write(b'\n(Join-Path $PSScriptRoot "Future.cs")\n(Join-Path $PSScriptRoot "tests\\FutureChecks.cs")')
        with self.assertRaises(FileNotFoundError):
            pkg.snapshot(self.root)
        for name in ("Future.cs", "tests/FutureChecks.cs", "Unused.cs", "tests/Unused.cs"):
            (local / name).write_bytes(b"// synthetic new source")
        changed = pkg.snapshot(self.root)
        self.assertEqual(set(changed) - set(self.sources),
                         {pkg.BASE + "Future.cs", pkg.BASE + "tests/FutureChecks.cs"})

    def test_rejects_sensitive_data_or_binary_in_allowed_file(self):
        target = self.root / pkg.BASE / "README.md"
        for data in (b"-----BEGIN " + b"PRIVATE KEY-----", b"api_key" + b' = "temporary"',
                     b"C:/" + b"Users/fixture/fake", b"\x00"):
            target.write_bytes(data)
            with self.assertRaises(ValueError):
                pkg.snapshot(self.root)

    def test_rejects_files_linked_outside(self):
        name = pkg.BASE + "README.md"
        path = self.root / name
        try:
            (self.root.parent / "other.txt").hardlink_to(path)
        except OSError:
            self.skipTest("This volume does not support hard links")
        with self.assertRaises(ValueError):
            pkg.snapshot(self.root)

    def test_rejects_changed_zip_and_sidecars(self):
        self.publish()
        for name, data in self.expected.items():
            with self.subTest(name=name):
                path = self.output / name
                path.write_bytes(bytes([data[0] ^ 1]) + data[1:])
                with self.assertRaises(ValueError):
                    pkg.verify(self.output, self.expected)
                path.write_bytes(data)
        buf = io.BytesIO(self.expected[pkg.ARCHIVE])
        with zipfile.ZipFile(buf, "a") as archive:
            archive.writestr("unexpected.txt", "synthetic sentinel")
        (self.output / pkg.ARCHIVE).write_bytes(buf.getvalue())
        with self.assertRaises(ValueError):
            pkg.verify(self.output, self.expected)

    def test_never_overwrites_an_earlier_delivery(self):
        self.output.mkdir()
        target = self.output / pkg.CHECKSUM
        target.write_bytes(b"older")
        with self.assertRaises(ValueError):
            self.publish()
        self.assertEqual(list(self.output.iterdir()), [target])
        self.assertEqual(target.read_bytes(), b"older")

    def test_rejects_source_changes_during_packaging(self):
        (self.root / pkg.BASE / "README.md").write_bytes(b"changed")
        with self.assertRaises(ValueError):
            self.publish()
        self.assertEqual(list(self.output.iterdir()), [])


if __name__ == "__main__":
    unittest.main()
