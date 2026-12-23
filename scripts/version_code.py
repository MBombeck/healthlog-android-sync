#!/usr/bin/env python3
"""The version of a release from its tag, as lines for GITHUB_OUTPUT.

    scripts/version_code.py v1.2.3 $(git tag --list 'v*')

Android installs an update only with a higher versionCode, so it comes from the
tag alone and not from a counter somewhere, which a move or a rename would set
back. The last two digits are for betas; the release itself is 99.

>>> version_code("v0.6.0")
60099
>>> version_code("v1.2.3")
1020399
>>> version_code("v1.0.0-beta.2") < version_code("v1.0.0") < version_code("v1.0.1-beta.1")
True

v0.5.1 was the last one with a counted code, 114.

>>> 114 < version_code("v0.5.2-beta.1")
True

A tag of another form has none, and neither has one past the digits.

>>> version_code("v1.2"), version_code("v1.100.0"), version_code("v1.0.0-beta.99")
(None, None, None)

Building an old tag again does not make it the latest release.

>>> is_latest("v0.6.0", ["v0.6.0", "v0.10.0"]), is_latest("v0.10.0", ["v0.6.0", "v0.10.0", "vnext"])
(False, True)
"""
import re
import sys


def version_code(tag):
    parts = re.fullmatch(r"v(\d+)\.(\d{1,2})\.(\d{1,2})(?:-beta\.(\d{1,2}))?", tag)
    if not parts:
        return None
    major, minor, patch = (int(n) for n in parts.groups()[:3])
    beta = 99 if parts[4] is None else int(parts[4])
    if parts[4] is not None and not 1 <= beta <= 98:
        return None
    return major * 1_000_000 + minor * 10_000 + patch * 100 + beta


def is_latest(tag, tags):
    return all(version_code(tag) >= (version_code(other) or 0) for other in tags)


if __name__ == "__main__":
    tag, tags = sys.argv[1], sys.argv[2:]
    if version_code(tag) is None:
        sys.exit(f"{tag} is no release tag: vX.Y.Z or vX.Y.Z-beta.N")
    print(f"name={tag[1:]}\ncode={version_code(tag)}\nlatest={str(is_latest(tag, tags)).lower()}")
