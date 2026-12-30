"""Synthetic release-tool checks in disposable local folders. No network or real publication."""
from __future__ import annotations

import contextlib
import hashlib
import importlib.util
import io
import json
import os
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(filename))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


pack = load("pack_v0012", "package-source-v0010.py")
publish = load("publish_v0012", "publish-v0012-manifest.py")


class V12ReleaseTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="pangdu-v0012-synthetic-")
        self.base = Path(self.temp.name)
        self.project, self.root = self.base / "project", self.base / "updates"
        for folder in pack.SOURCE_DIRS:
            (self.project / folder).mkdir(parents=True, exist_ok=True)
        required = set(pack.REQUIRED) | {p.removeprefix("android/") for p in publish.REQUIRED_SOURCE
                                        if p != publish.SOURCE_INVENTORY}
        for name in required:
            path = self.project / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"Synthetic source/test material; not a release")
        self.write_project("app/build.gradle.kts", b'versionCode = 12\nversionName = "0.012"\n')
        self.write_project("app/src/main/assets/licenses/MIKA_CONTROL_SOURCE.json", json.dumps({"commit": pack.MIKA_COMMIT,
                           "license": "Apache-2.0; preserved upstream license"}).encode())
        # Reuse only the public upstream Apache license, no real APK or private data.
        license_file = Path(__file__).resolve().parent.parent / "app/src/main/assets/licenses/MIKA_CONTROL_LICENSE.txt"
        self.write_project("app/src/main/assets/licenses/MIKA_CONTROL_LICENSE.txt", license_file.read_bytes())
        self.write_project("app/src/main/assets/help/execution.html", b"<!doctype html><title>Synthetic test help</title>")
        entries = []
        for name in sorted(publish.REQUIRED_SOURCE):
            if name.startswith(publish.LICENSE_PREFIX) and not name.endswith("ENHANCED-SOURCE-MANIFEST.json"):
                path = self.project / name.removeprefix("android/")
                entries.append({"file": name.removeprefix(publish.LICENSE_PREFIX), "bytes": path.stat().st_size,
                                "sha256": publish.digest(path)})
        self.write_project("app/src/main/assets/licenses/ENHANCED-SOURCE-MANIFEST.json",
                           json.dumps({"files": entries}).encode())
        for folder in ("apks", "sources", "help"):
            (self.root / folder).mkdir(parents=True)
        self.source = self.root / "sources" / publish.SOURCE_NAME
        with mock.patch.object(sys, "argv", ["pack", "--project-root", str(self.project), "--version", "0.012",
                                             "--output", str(self.source)]), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, pack.main())
        (self.root / "help/execution.html").write_bytes((self.project / "app/src/main/assets/help/execution.html").read_bytes())
        self.old = {"packageName": "cn.pocket.assistant", "versionName": "0.011", "versionCode": 11}
        (self.root / "latest.json").write_bytes((json.dumps(self.old, indent=2) + "\n").encode())
        self.make_apk("arm64-v8a")

    def tearDown(self):
        self.temp.cleanup()

    def write_project(self, name, data):
        (self.project / name).write_bytes(data)

    def make_apk(self, abi):
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            for name in ("AndroidManifest.xml", "classes.dex", f"lib/{abi}/libsynthetic.so"):
                archive.writestr(name, b"Synthetic fixture; NOT INSTALLABLE OR SIGNED")
        raw = buffer.getvalue()
        checksum = hashlib.sha256(raw).hexdigest()
        name = f"pangdu-0.012-12-{checksum[:12]}.apk"
        self.apk = self.root / "apks" / name
        self.apk.write_bytes(raw)
        self.new = {"packageName": "cn.pocket.assistant", "versionName": "0.012", "versionCode": 12, "minSdk": 34,
                    "apkUrl": f"https://legacy.example.com/pangdu-updates/apks/{name}", "sha256": checksum,
                    "sizeBytes": len(raw), "notes": "Synthetic validation only; never publish"}
        (self.root / publish.STAGED_NAME).write_text(json.dumps(self.new), encoding="utf-8")

    def validate(self):
        return publish.validate(self.root, publish.digest(self.source))

    def run_main(self, publish_flag=False):
        args = ["publish", "--root", str(self.root), "--source-sha256", publish.digest(self.source)]
        if publish_flag:
            args.append("--publish")
        output = io.StringIO()
        with mock.patch.object(sys, "argv", args), contextlib.redirect_stdout(output):
            self.assertEqual(0, publish.main())
        return json.loads(output.getvalue())

    def rewrite_source(self, changes, reindex=False):
        with zipfile.ZipFile(self.source) as archive:
            contents = {name: archive.read(name) for name in archive.namelist()}
        contents.update(changes)
        if reindex:
            inventory = json.loads(contents[publish.SOURCE_INVENTORY])
            inventory["files"] = [{"path": name, "sizeBytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
                                  for name, data in sorted(contents.items()) if name != publish.SOURCE_INVENTORY]
            inventory["fileCount"] = len(inventory["files"])
            inventory["sourceBytes"] = sum(e["sizeBytes"] for e in inventory["files"])
            contents[publish.SOURCE_INVENTORY] = json.dumps(inventory).encode()
        with zipfile.ZipFile(self.source, "w") as archive:
            for name, data in contents.items():
                archive.writestr(name, data)

    def test_validate_does_not_change_feed_or_staging_and_source_includes_new_tools(self):
        current = (self.root / "latest.json").read_bytes()
        staged = (self.root / publish.STAGED_NAME).read_bytes()
        result = self.run_main()
        self.assertTrue(result["validated"])
        self.assertFalse(result["published"])
        self.assertEqual("arm64-v8a", result["abi"])
        self.assertEqual(current, (self.root / "latest.json").read_bytes())
        self.assertEqual(staged, (self.root / publish.STAGED_NAME).read_bytes())
        self.assertFalse((self.root / publish.BACKUP_NAME).exists())
        with zipfile.ZipFile(self.source) as archive:
            for name in ("build-compact.ps1", "tools/apk-size-report.py", "tools/publish-v0012-manifest.py",
                         "tools/test-v0012-release-tools.py", "app/release-smoke-abi.pro"):
                self.assertIn("android/" + name, archive.namelist())

    def test_wrong_live_or_staged_version_is_rejected(self):
        current = self.root / "latest.json"
        before = current.read_bytes()
        for code, version in ((9, "0.009"), (11, "0.012"), (10, "0.009"), (True, "0.011")):
            with self.subTest(code=code, version=version):
                current.write_text(json.dumps({**self.old, "versionCode": code, "versionName": version}), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "Live release"):
                    self.validate()
        current.write_bytes(before)
        (self.root / publish.STAGED_NAME).write_text(json.dumps({**self.new, "versionCode": 13}), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Staged release"):
            self.validate()
        self.assertEqual(before, current.read_bytes())

    def test_apk_source_and_help_hash_mismatches_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "source ZIP hash"):
            publish.validate(self.root, "0" * 64)
        original = self.apk.read_bytes()
        self.apk.write_bytes(original + b"modified")
        with self.assertRaisesRegex(ValueError, "APK size/hash"):
            self.validate()
        self.apk.write_bytes(original)
        (self.root / "help/execution.html").write_bytes(b"stale help")
        with self.assertRaisesRegex(ValueError, "Published help"):
            self.validate()

    def test_x86_64_validation_apk_cannot_be_published(self):
        self.make_apk("x86_64")
        with self.assertRaisesRegex(ValueError, "ARM64 only"):
            self.validate()

    def test_inventory_checks_every_source_file_even_with_a_matching_zip_digest(self):
        self.rewrite_source({"android/build-compact.ps1": b"tampered source"})
        with self.assertRaisesRegex(ValueError, "Source inventory"):
            self.validate()

    def test_source_version_and_fixed_mika_pin_are_checked(self):
        self.rewrite_source({"android/app/build.gradle.kts": b'versionCode = 10\nversionName = "0.011"\n'}, reindex=True)
        with self.assertRaisesRegex(ValueError, "Gradle version"):
            self.validate()
        self.rewrite_source({"android/app/build.gradle.kts": b'versionCode = 12\nversionName = "0.012"\n',
                             "android/app/src/main/assets/licenses/MIKA_CONTROL_SOURCE.json": json.dumps({"commit": "wrong", "license": "Apache-2.0"}).encode()}, reindex=True)
        with self.assertRaisesRegex(ValueError, "fixed Mika pin"):
            self.validate()

    def test_upstream_license_cannot_be_replaced_by_reindexing_it(self):
        self.rewrite_source({"android/app/src/main/assets/licenses/MIKA_CONTROL_LICENSE.txt": b"replaced license"}, reindex=True)
        with self.assertRaisesRegex(ValueError, "upstream Mika"):
            self.validate()

    def test_publish_creates_exact_backup_before_one_atomic_replace(self):
        current, staged = self.root / "latest.json", self.root / publish.STAGED_NAME
        before, after = current.read_bytes(), staged.read_bytes()
        actual_replace = os.replace
        def checked_replace(source, target):
            self.assertEqual(before, (self.root / publish.BACKUP_NAME).read_bytes())
            self.assertEqual(before, current.read_bytes())
            self.assertEqual(staged.resolve(), source)
            self.assertEqual(current.resolve(), target)
            return actual_replace(source, target)
        with mock.patch.object(publish.os, "replace", side_effect=checked_replace) as replace:
            self.assertTrue(self.run_main(publish_flag=True)["published"])
            replace.assert_called_once()
        self.assertEqual(after, current.read_bytes())
        self.assertEqual(before, (self.root / publish.BACKUP_NAME).read_bytes())
        self.assertFalse(staged.exists())

    def test_existing_backup_or_failed_replace_keeps_live_feed_unchanged(self):
        current = self.root / "latest.json"
        before = current.read_bytes()
        backup = self.root / publish.BACKUP_NAME
        backup.write_bytes(b"do not overwrite this backup")
        with self.assertRaises(FileExistsError):
            self.run_main(publish_flag=True)
        self.assertEqual(b"do not overwrite this backup", backup.read_bytes())
        self.assertEqual(before, current.read_bytes())
        backup.unlink()
        with mock.patch.object(publish.os, "replace", side_effect=OSError("synthetic replace failure")):
            with self.assertRaises(OSError):
                self.run_main(publish_flag=True)
        self.assertEqual(before, current.read_bytes())
        self.assertEqual(before, backup.read_bytes())
        self.assertTrue((self.root / publish.STAGED_NAME).exists())


if __name__ == "__main__":
    unittest.main(verbosity=2)

