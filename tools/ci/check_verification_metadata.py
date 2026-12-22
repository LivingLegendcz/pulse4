#!/usr/bin/env python3
"""Audit 2026-12-22 (9, finding 26): regenerated dependency verification metadata may add components and versions,
but a checksum of an artifact that was already pinned must not change. Usage: check_verification_metadata.py OLD NEW"""
import sys
import xml.etree.ElementTree as ET

NS = "{https://schema.gradle.org/dependency-verification}"


def checksums(path):
    out = {}
    root = ET.parse(path).getroot()
    for comp in root.iter(NS + "component"):
        key = (comp.get("group"), comp.get("name"), comp.get("version"))
        for art in comp.iter(NS + "artifact"):
            for sha in art.iter(NS + "sha256"):
                out[key + (art.get("name"),)] = sha.get("value")
    return out


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    old, new = checksums(sys.argv[1]), checksums(sys.argv[2])
    changed = [(k, v, new[k]) for k, v in old.items() if k in new and new[k] != v]
    for (group, name, version, artifact), was, now in changed:
        print(f"CHANGED {group}:{name}:{version} {artifact}: {was} -> {now}")
    if changed:
        print(f"{len(changed)} pinned checksum(s) changed; refusing to commit the regenerated metadata.")
        return 1
    print(f"OK: {len(old)} pinned checksums unchanged, {len(set(new) - set(old))} new.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
