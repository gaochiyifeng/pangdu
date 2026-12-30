"""Use RFC 8032 public test vectors, no signing keys and no network."""
import hashlib
import tempfile
import unittest
from pathlib import Path
import stable_manifest as sm


class TestStableManifest(unittest.TestCase):
    key = "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="
    signature = "5VZDAMNgrHKQhuLMgG6CioSHfx645dl02HPgZSJJAVVfuIIVkKM7rMYeOXAc+bRr0lv18FlbviRlUUFDjnoQCw=="
    p = {"highestPublishedCode":"13", "manifestKeyId":"vector", "manifestPublicKeyBase64":key,
         "stableFeed":"https://example.org/updates/stable/latest.json"}
    m = {"schemaVersion":2, "channel":"stable", "keyId":"vector", "issuedAt":1700000000,
         "expiresAt":1700604800, "packageName":"cn.pocket.assistant", "versionCode":14,
         "versionName":"0.014", "minSdk":31, "apkUrl":"https://example.org/updates/stable/apks/pangdu-14.apk",
         "sha256":"a"*64, "sizeBytes":72, "notes":"胖嘟\n一二"}

    def test_public_ed25519_vector(self):
        sm.verify(self.key, b"", self.signature)
        for data in (b"\x00", sm.payload(self.m)):
            with self.assertRaises(ValueError):
                sm.verify(self.key, data, self.signature)

    def test_canonical_payload(self):
        self.assertEqual(hashlib.sha256(sm.payload(self.m)).hexdigest(),
                         "40a72f7d91b31d94d5108568591d498d288f5ddb4c3ab2c9de2b9429427cd6c7")
        self.assertEqual(sm.payload(self.m), sm.payload(dict(reversed(list(self.m.items())))))

    def test_validation(self):
        sm.validate(self.m, self.p, 1700000000)
        for k, v in (("versionCode",13),("versionCode",True),("channel","test"),("expiresAt",1700000000),
                     ("issuedAt",1700000301),("extra",True),("sizeBytes",400 * 1024 * 1024 + 1),
                     ("apkUrl","https://other.example/updates/stable/apks/pangdu-1.apk"),
                     ("apkUrl","https://example.org/updates/stable/apks/../pangdu-1.apk"),
                     ("notes","🥇"*8001), ("sha256", "B"*64)):
            with self.subTest(k=k, v=str(v)[:25]), self.assertRaises(ValueError):
                sm.validate({**self.m, k:v}, self.p, 1700000000)

    def test_cannot_finalize_bad_signature_or_modified_apk(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            (path / "apks").mkdir()
            apk = path / "apks" / "pangdu-14.apk"
            apk.write_bytes(b"x"*72)
            original = {k:self.m[k] for k in sm.FIELDS[5:]}
            original["sha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
            sm.save(path / "unsigned.json", sm.encode(original))
            sm.prepare(path / "unsigned.json", self.p, 1700000000)
            sm.save(path / "signature.txt", self.signature.encode())
            for step in (0,1):
                if step:
                    apk.write_bytes(b"y"*72)
                with self.assertRaisesRegex(ValueError, "hash" if step else "signature"):
                    sm.finalize(path / "request.json", self.p, 1700000000, path / "signature.txt")
                self.assertFalse((path / "latest.json").exists())

    def test_duplicate_field(self):
        with tempfile.TemporaryDirectory() as folder:
            p = Path(folder) / "request.json"
            p.write_text('{"channel":1,"channel":2}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Repeated"):
                sm.read_json(p)


if __name__ == "__main__":
    unittest.main()
