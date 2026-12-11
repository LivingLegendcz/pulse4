#!/usr/bin/env python3
"""Lokalizace (bod 32): Text("literal") -> Text(stringResource(R.string.key)), zapis values/ (cs, vychozi) a values-en/ (en)."""
# Pouziti: python3 scripts/l10n_extract.py app/src/main/res cs.txt en.txt soubory.kt...
# cs.txt a en.txt maji stejny pocet radku (cesky literal / anglicky preklad).
import re, sys, json, unicodedata, pathlib, html
PAT = re.compile(r'(?<![\w.])Text\(\s*"((?:[^"\\$]|\\.)*)"(?=\s*[,)])')
res_dir = pathlib.Path(sys.argv[1]); cs_list = sys.argv[2]; en_list = sys.argv[3]; files = sys.argv[4:]
cs = [l.rstrip('\n') for l in open(cs_list, encoding='utf-8')]
en = [l.rstrip('\n') for l in open(en_list, encoding='utf-8')]
assert len(cs) == len(en), (len(cs), len(en))
def slug(s):
    s = unicodedata.normalize('NFKD', s).encode('ascii', 'ignore').decode().lower()
    s = re.sub(r'[^a-z0-9]+', '_', s).strip('_')
    s = '_'.join(s.split('_')[:6]) or 'text'
    return ('t_' + s) if s[0].isdigit() else s
def load(p):
    d = {}
    if p.exists():
        for m in re.finditer(r'<string name="([^"]+)">(.*?)</string>', p.read_text(encoding='utf-8'), re.S):
            d[m.group(1)] = m.group(2)
    return d
def esc(s):
    s = s.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
    s = re.sub(r"(?<!\\)'", r"\\'", s)
    if s[:1] in '@?': s = '\\' + s
    return s
# Vychozi values/ zustava cesky (jako dosud), anglictina je ve values-en/.
en_path = res_dir / 'values-en' / 'strings.xml'; cs_path = res_dir / 'values' / 'strings.xml'
en_res = load(en_path); cs_res = load(cs_path)
by_cs = {}
for k, v in cs_res.items():
    by_cs[v] = k
keys = {}
for c, e in zip(cs, en):
    ec = esc(c)
    if ec in by_cs:
        keys[c] = by_cs[ec]; continue
    base = 'ui_' + slug(c); k = base; i = 2
    while k in cs_res or k in en_res:
        k = f'{base}_{i}'; i += 1
    cs_res[k] = ec; en_res[k] = esc(e); by_cs[ec] = k; keys[c] = k
n = 0
for f in files:
    p = pathlib.Path(f); s = p.read_text(encoding='utf-8')
    def rep(m):
        global n
        t = m.group(1)
        if t in keys:
            n += 1
            return f'Text(stringResource(R.string.{keys[t]})'
        return m.group(0)
    s2 = PAT.sub(rep, s)
    if s2 != s:
        for imp in ['import androidx.compose.ui.res.stringResource', 'import app.pulse4.android.R']:
            if imp not in s2:
                mm = re.search(r'(?m)^import .*$', s2)
                s2 = s2[:mm.start()] + imp + '\n' + s2[mm.start():]
        p.write_text(s2, encoding='utf-8')
def write(path, d, header):
    path.parent.mkdir(parents=True, exist_ok=True)
    out = ['<?xml version="1.0" encoding="utf-8"?>', header, '<resources>']
    if 'app_name' in d:
        out.append(f'    <string name="app_name" translatable="false">Pulse4</string>')
    for k in sorted(x for x in d if x != 'app_name'):
        out.append(f'    <string name="{k}">{d[k]}</string>')
    out.append('</resources>'); path.write_text('\n'.join(out) + '\n', encoding='utf-8')
cs_res['app_name'] = 'Pulse4'; en_res.pop('app_name', None)
write(en_path, en_res, '<!-- English UI strings (bod 32 analyzy). Generated keys: scripts/l10n_extract.py -->')
write(cs_path, cs_res, '<!-- Vychozi ceske UI texty (bod 32 analyzy). Anglictina je ve values-en/. -->')
print('replaced', n, 'keys', len(cs_res))
