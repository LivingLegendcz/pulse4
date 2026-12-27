#!/usr/bin/env python3
"""Audit 2026-12-22 (9, finding 26): regenerated dependency verification metadata may add components and versions,
but a checksum of an artifact that was already pinned must not change. Usage: check_verification_metadata.py OLD NEW"""
import sys
import xml.etree.ElementTree as ET

NS = "{https://schema.gradle.org/dependency-verification}"


def checksums(path):
    """Every trusted sha256 of each artifact: the value and each also-trust (audit 2026-12-23, 10, finding 36)."""
    out = {}
    root = ET.parse(path).getroot()
    for comp in root.iter(NS + "component"):
        key = (comp.get("group"), comp.get("name"), comp.get("version"))
        for art in comp.iter(NS + "artifact"):
            values = set()
            for sha in art.iter(NS + "sha256"):
                values.add(sha.get("value"))
                for also in sha.iter(NS + "also-trust"):
                    values.add(also.get("value"))
            out[key + (art.get("name"),)] = frozenset(values)
    return out


def configuration(path):
    """The settings and trust rules above the components. A rule added there would switch checking off for whatever
    it matches, so the block must come out of a regeneration exactly as it went in."""
    conf = ET.parse(path).getroot().find(NS + "configuration")
    return "" if conf is None else "".join(ET.tostring(conf, encoding="unicode").split())


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    old, new = checksums(sys.argv[1]), checksums(sys.argv[2])
    changed = [(k, v, new[k]) for k, v in old.items() if k in new and new[k] != v]
    for (group, name, version, artifact), was, now in changed:
        print(f"CHANGED {group}:{name}:{version} {artifact}: {sorted(was)} -> {sorted(now)}")
    if configuration(sys.argv[1]) != configuration(sys.argv[2]):
        print("The <configuration> block (settings, trusted artifacts, keys) changed; refusing to commit.")
        return 1
    if changed:
        print(f"{len(changed)} pinned checksum(s) changed; refusing to commit the regenerated metadata.")
        return 1
    print(f"OK: {len(old)} pinned checksums unchanged, {len(set(new) - set(old))} new.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
