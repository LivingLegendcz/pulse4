#!/usr/bin/env python3
"""Vypise Text("...") literaly z danych souboru do JSON (bod 32): python3 scripts/l10n_list.py list out.json soubory..."""
import re, sys, json, unicodedata, pathlib
PAT = re.compile(r'(?<![\w.])Text\(\s*"((?:[^"\\$]|\\.)*)"(?=\s*[,)])')
def slug(s):
    s = unicodedata.normalize('NFKD', s).encode('ascii','ignore').decode().lower()
    s = re.sub(r'[^a-z0-9]+','_', s).strip('_')
    return '_'.join(s.split('_')[:6]) or 'text'
def main(mode, mapfile, files):
    m = json.load(open(mapfile)) if pathlib.Path(mapfile).exists() else {}
    for f in files:
        src = pathlib.Path(f).read_text(encoding='utf-8')
        texts = [t for t in PAT.findall(src) if t.strip() and re.search(r'[A-Za-zÁ-ž]', t)]
        if mode == 'list':
            for t in texts:
                m.setdefault(t, {"key": None, "en": None, "files": []})
                if f not in m[t]["files"]: m[t]["files"].append(f)
    json.dump(m, open(mapfile,'w'), ensure_ascii=False, indent=1)
    print(len(m))
if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2], sys.argv[3:])
