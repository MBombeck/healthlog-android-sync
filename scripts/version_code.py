#!/usr/bin/env python3
"""The version of a release from its tag, as lines for GITHUB_OUTPUT.

    scripts/version_code.py v1.2.3

Android installs an update only with a higher versionCode, so it comes from the
tag alone and not from a counter somewhere, which a move or a rename would set
back. It ends in 99, which leaves numbers below a release for a build before it.

>>> version_code("v0.6.0")
60099
>>> version_code("v1.2.3")
1020399
>>> version_code("v0.99.99") < version_code("v1.0.0") < version_code("v1.0.1") < version_code("v1.1.0")
True

v0.5.1 was the last one with a counted code, 114.

>>> 114 < version_code("v0.5.2")
True

A tag of another form has none, and neither has one past the digits.

>>> version_code("v1.2"), version_code("v1.100.0"), version_code("v1.0.0-beta.1")
(None, None, None)
"""
import re
import sys


def version_code(tag):
    parts = re.fullmatch(r"v(\d+)\.(\d{1,2})\.(\d{1,2})", tag)
    if not parts:
        return None
    major, minor, patch = map(int, parts.groups())
    return major * 1_000_000 + minor * 10_000 + patch * 100 + 99


if __name__ == "__main__":
    tag = sys.argv[1]
    if version_code(tag) is None:
        sys.exit(f"{tag} is no release tag: vX.Y.Z")
    print(f"name={tag[1:]}\ncode={version_code(tag)}")
