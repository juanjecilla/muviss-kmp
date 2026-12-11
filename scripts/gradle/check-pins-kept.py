#!/usr/bin/env python3
"""Fails when a write run changed what an existing checksum trusts (#1267 review).

    check-pins-kept.py <metadata before the write run> <metadata after it>

With --write-verification-metadata, Gradle does not fail on a download whose digest differs from the
entry already in the file: it keeps the entry and adds the new digest under it as <also-trust>. A
later strict run then accepts either digest, so it proves nothing about the original pin. This
compares the two files: every artifact that had checksums before must trust exactly the same values
after (its own and any also-trust it already had), and no new artifact may carry an also-trust.
New artifacts with a single checksum are what a write run is for, and pass.
"""
import sys
import xml.etree.ElementTree as ET

NS = "{https://schema.gradle.org/dependency-verification}"


def trusted(path):
    """{(group, name, version, artifact, kind): set of trusted values}, and the keys with an also-trust."""
    try:
        root = ET.parse(path).getroot()
    except (ET.ParseError, OSError) as e:
        raise ValueError(f"{path}: {e}") from e
    out, also = {}, set()
    components = root.find(NS + "components")
    for comp in components if components is not None else ():
        for art in comp.findall(NS + "artifact"):
            for checksum in art:
                key = (comp.get("group"), comp.get("name"), comp.get("version"), art.get("name"),
                       checksum.tag.removeprefix(NS))
                values = out.setdefault(key, set())
                values.add(checksum.get("value"))
                for extra in checksum.findall(NS + "also-trust"):
                    values.add(extra.get("value"))
                    also.add(key)
    return out, also


def problems(before_path, after_path):
    before, _ = trusted(before_path)
    after, also = trusted(after_path)
    found = []
    for key, values in sorted(before.items()):
        now = after.get(key, set())
        if now != values:
            added, removed = sorted(now - values), sorted(values - now)
            found.append(f"{':'.join(key[:3])} {key[3]} {key[4]}: the pin changed "
                         f"(now also trusts {added}, no longer trusts {removed}); "
                         "the downloaded archive does not match the entry already in the file")
    for key in sorted(also - before.keys()):
        found.append(f"{':'.join(key[:3])} {key[3]} {key[4]}: a new entry with an also-trust")
    return found


def main(argv):
    if len(argv) != 3:
        print(__doc__.strip().splitlines()[2].strip(), file=sys.stderr)
        return 2
    try:
        found = problems(argv[1], argv[2])
    except ValueError as e:
        print(f"::error::{e}")
        return 1
    for line in found:
        print(f"::error::{line}")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
