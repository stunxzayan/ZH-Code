#!/usr/bin/env python3
"""Turn a vMAJOR.MINOR.PATCH[pre] tag into Android version fields."""
from __future__ import annotations

import re
import sys

TAG = re.compile(r"^v([0-9]{1,2})\.([0-9]{1,2})\.([0-9]{1,2})(?:-[A-Za-z0-9.-]{1,32})?(?:\+[A-Za-z0-9.-]{1,32})?$")


def version_fields(tag: str) -> dict[str, str]:
    match = TAG.fullmatch(tag)
    if not match:
        raise ValueError("release tags must look like vMAJOR.MINOR.PATCH[-pre]")
    major, minor, patch = (int(part) for part in match.group(1, 2, 3))
    version_name = tag[1:]
    return {
        "version_name": version_name,
        "version_code": str(major * 10_000 + minor * 100 + patch),
        "apk_name": f"zh-code-{version_name}.apk",
    }


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("usage: tag_version.py TAG", file=sys.stderr)
        return 2
    try:
        fields = version_fields(argv[1])
    except ValueError as error:
        print(f"tag version error: {error}", file=sys.stderr)
        return 2
    for key, value in fields.items():
        print(f"{key}={value}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
