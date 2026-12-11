#!/usr/bin/env python3
"""Prevede `runCatching` na `runCatchingCancellable` (bod 42 analyzy).

Pouziti: python3 scripts/migrate_run_catching.py app/src/main ui-logic/src/main ...
Runtime: nepouzivat v rns-core a backup (nezavisi na :domain).
"""
import re, sys, pathlib
pat = re.compile(r'(?<![.\w])runCatching(?=\s*[{<(])')
total = 0
for root in sys.argv[1:]:
    for f in pathlib.Path(root).rglob('*.kt'):
        s = f.read_text(encoding='utf-8')
        if f.name == 'SafeCall.kt':
            continue
        n = len(pat.findall(s))
        if not n:
            continue
        s = pat.sub('runCatchingCancellable', s)
        s = re.sub(r'@runCatching\b', '@runCatchingCancellable', s)
        pkg = re.search(r'(?m)^package (\S+)', s)
        if 'import app.pulse4.domain.runCatchingCancellable' not in s and not (pkg and pkg.group(1) == 'app.pulse4.domain'):
            m = re.search(r'(?m)^import .*$', s)
            line = 'import app.pulse4.domain.runCatchingCancellable\n'
            if m:
                s = s[:m.start()] + line + s[m.start():]
            else:
                s = re.sub(r'(?m)^(package .*\n)', r'\1\n' + line, s, count=1)
        f.write_text(s, encoding='utf-8')
        total += n
print('replaced', total)
