#!/usr/bin/env python3
"""Build the `latest.json` update manifest for a tagged ZH Code release."""
from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import os
import pathlib
import re
import sys

SCHEMA = 1
PACKAGE = "dev.zhcode.app"
REPO = "stunxzayan/ZH-Code"
MIN_APK_BYTES = 1_048_576
MAX_APK_BYTES = 256 * 1024 * 1024
MAX_NOTES_CHARS = 4_000

VERSION_NAME = re.compile(
    r"^[0-9]{1,4}(?:\.[0-9]{1,4}){1,3}(?:-[A-Za-z0-9.-]{1,32})?(?:\+[A-Za-z0-9.-]{1,32})?$"
)
TAG = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$")
APK_FILE = re.compile(r"^zh-code(?:-[A-Za-z0-9][A-Za-z0-9._+-]{0,63})?\.apk$")
PUBLISHED_AT = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$")
CONTROL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")


def _valid_tag(tag: str) -> bool:
    return bool(TAG.fullmatch(tag)) and ".." not in tag and tag not in (".", "..")


def build_manifest(
    apk_path: pathlib.Path | str,
    *,
    tag: str,
    version_name: str,
    version_code: int,
    notes: str = "",
    published_at: str | None = None,
) -> dict:
    if not _valid_tag(tag):
        raise ValueError("invalid release tag")
    if not VERSION_NAME.fullmatch(version_name):
        raise ValueError("invalid version name")
    if not 1 <= int(version_code) <= 2_147_483_647:
        raise ValueError("version code must be between 1 and 2147483647")
    if not isinstance(notes, str) or len(notes) > MAX_NOTES_CHARS or CONTROL.search(notes):
        raise ValueError("release notes are invalid or exceed 4000 characters")
    if published_at is None:
        published_at = _dt.datetime.now(_dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    if not PUBLISHED_AT.fullmatch(published_at):
        raise ValueError("published-at must be UTC ISO-8601 (YYYY-MM-DDTHH:MM:SSZ)")

    path = pathlib.Path(apk_path)
    if not path.is_file():
        raise ValueError("APK file does not exist")
    if not APK_FILE.fullmatch(path.name):
        raise ValueError("APK file name must match zh-code*.apk")
    size = path.stat().st_size
    if not MIN_APK_BYTES <= size <= MAX_APK_BYTES:
        raise ValueError("APK size is outside the accepted bounds")
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    sha256 = digest.hexdigest()
    return {
        "schema": SCHEMA,
        "package": PACKAGE,
        "version_code": int(version_code),
        "version_name": version_name,
        "apk_url": f"https://github.com/{REPO}/releases/download/{tag}/{path.name}",
        "sha256": sha256,
        "size_bytes": size,
        "published_at": published_at,
        "notes": notes,
    }


def write_manifest(output: pathlib.Path | str, manifest: dict) -> None:
    destination = pathlib.Path(output)
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_name(destination.name + ".new")
    temporary.write_text(json.dumps(manifest, separators=(",", ":"), ensure_ascii=False), encoding="utf-8")
    os.replace(temporary, destination)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--version-code", required=True, type=int)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--notes-file")
    parser.add_argument("--published-at")
    parser.add_argument("--output", required=True)
    args = parser.parse_args(argv)
    try:
        notes = ""
        if args.notes_file:
            notes = pathlib.Path(args.notes_file).read_text(encoding="utf-8")
        manifest = build_manifest(
            args.apk,
            tag=args.tag,
            version_name=args.version_name,
            version_code=args.version_code,
            notes=notes,
            published_at=args.published_at,
        )
        write_manifest(args.output, manifest)
    except (OSError, ValueError) as error:
        print(f"release manifest error: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
