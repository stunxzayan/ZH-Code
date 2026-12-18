"""Release manifest and tag-version helper tests (no network)."""
import contextlib
import hashlib
import io
import json
import pathlib
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "release"))

import make_manifest  # noqa: E402
import tag_version  # noqa: E402


class ReleaseManifestTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="zh-release-test-")
        self.dir = pathlib.Path(self.temp.name)

    def tearDown(self):
        self.temp.cleanup()

    def apk(self, name="zh-code-0.3.0.apk", size=make_manifest.MIN_APK_BYTES, fill=b"z"):
        path = self.dir / name
        chunk = fill * 65_536
        with path.open("wb") as handle:
            remaining = size
            while remaining > 0:
                part = chunk[:remaining]
                handle.write(part)
                remaining -= len(part)
        return path

    def test_builds_valid_manifest_and_writes_atomically(self):
        apk = self.apk()
        expected_sha = hashlib.sha256(apk.read_bytes()).hexdigest()
        manifest = make_manifest.build_manifest(
            apk,
            tag="v0.3.0",
            version_name="0.3.0",
            version_code=300,
            notes="Line one\nLine two",
            published_at="2026-12-18T18:00:00Z",
        )
        self.assertEqual(1, manifest["schema"])
        self.assertEqual("dev.zhcode.app", manifest["package"])
        self.assertEqual(300, manifest["version_code"])
        self.assertEqual("0.3.0", manifest["version_name"])
        self.assertEqual(
            "https://github.com/stunxzayan/ZH-Code/releases/download/v0.3.0/zh-code-0.3.0.apk",
            manifest["apk_url"],
        )
        self.assertEqual(expected_sha, manifest["sha256"])
        self.assertEqual(make_manifest.MIN_APK_BYTES, manifest["size_bytes"])
        self.assertEqual("2026-12-18T18:00:00Z", manifest["published_at"])
        self.assertEqual("Line one\nLine two", manifest["notes"])

        output = self.dir / "dist" / "latest.json"
        make_manifest.write_manifest(output, manifest)
        self.assertEqual(manifest, json.loads(output.read_text()))
        self.assertFalse((self.dir / "dist" / "latest.json.new").exists())

    def test_cli_reads_notes_file_and_published_at(self):
        apk = self.apk()
        notes = self.dir / "notes.txt"
        notes.write_text("Release notes from a tag")
        output = self.dir / "latest.json"
        with contextlib.redirect_stdout(io.StringIO()):
            code = make_manifest.main([
                "--tag", "v0.3.0",
                "--version-name", "0.3.0",
                "--version-code", "300",
                "--apk", str(apk),
                "--notes-file", str(notes),
                "--published-at", "2026-12-18T18:00:00Z",
                "--output", str(output),
            ])
        self.assertEqual(0, code)
        data = json.loads(output.read_text())
        self.assertEqual("Release notes from a tag", data["notes"])
        self.assertEqual("2026-12-18T18:00:00Z", data["published_at"])

    def test_rejects_unsafe_or_incomplete_inputs(self):
        apk = self.apk()
        small = self.apk("zh-code-small.apk", size=1_024)
        cases = [
            {"tag": "v0.3.0/../x"},
            {"tag": ".."},
            {"version_name": "latest"},
            {"version_code": 0},
            {"version_code": 2_147_483_648},
            {"notes": "x" * 4_001},
            {"notes": "bad\u0000note"},
            {"published_at": "2026-12-18 18:00:00"},
            {"apk_path": self.dir / "tool.apk"},
            {"apk_path": self.dir / "missing.apk"},
            {"apk_path": small},
        ]
        baseline = {
            "apk_path": apk,
            "tag": "v0.3.0",
            "version_name": "0.3.0",
            "version_code": 300,
            "notes": "ok",
            "published_at": "2026-12-18T18:00:00Z",
        }
        for override in cases:
            with self.subTest(override=override):
                args = {**baseline, **override}
                apk_path = args.pop("apk_path")
                with self.assertRaises(ValueError):
                    make_manifest.build_manifest(apk_path, **args)

    def test_apk_name_must_match_zh_code_pattern(self):
        for name in ("tool.apk", "zh-code.exe", "zh-code-.apk", "zh code.apk"):
            with self.subTest(name=name):
                path = self.apk(name)
                with self.assertRaises(ValueError):
                    make_manifest.build_manifest(
                        path,
                        tag="v0.3.0",
                        version_name="0.3.0",
                        version_code=300,
                    )
        plus = self.apk("zh-code-1.2.3-beta+4.apk")
        manifest = make_manifest.build_manifest(
            plus,
            tag="v1.2.3-beta+4",
            version_name="1.2.3-beta+4",
            version_code=10_203,
            published_at="2026-12-18T18:00:00Z",
        )
        self.assertTrue(manifest["apk_url"].endswith("/v1.2.3-beta+4/zh-code-1.2.3-beta+4.apk"))


class TagVersionTests(unittest.TestCase):
    def test_parses_release_tags(self):
        self.assertEqual(
            {
                "version_name": "0.3.0",
                "version_code": "300",
                "apk_name": "zh-code-0.3.0.apk",
            },
            tag_version.version_fields("v0.3.0"),
        )
        self.assertEqual(
            {
                "version_name": "1.2.3-beta+4",
                "version_code": "10203",
                "apk_name": "zh-code-1.2.3-beta+4.apk",
            },
            tag_version.version_fields("v1.2.3-beta+4"),
        )

    def test_rejects_non_release_tags(self):
        for tag in ("0.3.0", "v1.2", "v1.2.3.4", "v100.0.0", "v1.2.3/", "v1.2.3\n", "v1.2.x"):
            with self.subTest(tag=tag):
                with self.assertRaises(ValueError):
                    tag_version.version_fields(tag)

    def test_cli_prints_github_outputs(self):
        stdout = io.StringIO()
        with contextlib.redirect_stdout(stdout):
            code = tag_version.main(["tag_version.py", "v0.3.0"])
        self.assertEqual(0, code)
        self.assertEqual(
            "version_name=0.3.0\nversion_code=300\napk_name=zh-code-0.3.0.apk\n",
            stdout.getvalue(),
        )
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            self.assertEqual(2, tag_version.main(["tag_version.py", "bad"]))
        self.assertIn("vMAJOR.MINOR.PATCH", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
