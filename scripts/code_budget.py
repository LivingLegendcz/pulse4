#!/usr/bin/env python3
"""Hlídá, aby kód aplikace a testů nerostl bez povšimnutí.

Kontroluje proti config/code-budget.json:
  * počet řádků kódu v každém modulu, zvlášť aplikace a testy (bez prázdných řádků a komentářů);
  * délku souborů: nový soubor smí mít nejvýš MAX_FILE řádků kódu, delší z dřívějška se smí jen zkracovat;
  * opakovaný kód: součet řádků ve shodných blocích (DUP_WINDOW a víc řádků), zvlášť aplikace a testy;
  * deklarace a texty, které nikdo nepoužívá (výjimky jsou v rozpočtu pod "unused_allowed").

Použití:
  scripts/code_budget.py                  kontrola (konec 1, když je něco přes limit)
  scripts/code_budget.py --update         sníží limity podle skutečnosti; nikdy je nezvýší
  scripts/code_budget.py --raise "důvod"  zvýší překročené limity a důvod zapíše do rozpočtu
"""
from __future__ import annotations

import argparse
import collections
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BUDGET = ROOT / "config" / "code-budget.json"
MAX_FILE = 800
DUP_WINDOW = 8
HEADROOM = 0.01  # rezerva nad skutečností, aby drobná oprava nevyžadovala změnu rozpočtu

TOKEN = re.compile(r'"""(?s:.*?)"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])\'|/\*(?s:.*?)\*/|//[^\n]*')
DECLARATION = re.compile(
    r"^[ \t]*((?:(?:public|private|internal|protected|override|open|abstract|final|const|lateinit|inline|suspend|data|"
    r"sealed|enum|annotation|value|operator|infix|tailrec|companion|expect|actual|external)[ \t]+)*)"
    r"(?:fun|val|var|class|object|interface|typealias)[ \t]+(?:<[^>\n]*>[ \t]*)?(?:[\w.<>?, ]+\.)?(\w+)",
    re.M,
)


def tracked() -> list[str]:
    out = subprocess.run(
        ["git", "ls-files", "-co", "--exclude-standard"], cwd=ROOT, check=True, capture_output=True, text=True
    ).stdout
    return sorted(p for p in set(out.splitlines()) if (ROOT / p).is_file())


def strip_comments(text: str) -> str:
    """Komentáře pryč, počet řádků zůstává."""
    def keep(m: re.Match[str]) -> str:
        t = m.group()
        return "\n" * t.count("\n") if t.startswith("/") else t
    return TOKEN.sub(keep, text)


def kind(path: str) -> str | None:
    source_set = re.search(r"(?:^|/)src/(\w+)/", path)
    if source_set is None:
        return None
    return "test" if "test" in source_set.group(1).lower() else "main"


def duplicated(files: dict[str, str]) -> int:
    """Kolik řádků leží v bloku DUP_WINDOW a víc řádků, který už jinde je (první výskyt se nepočítá)."""
    first: dict[tuple[str, ...], tuple[str, int]] = {}
    total = 0
    for path in sorted(files):
        lines = [re.sub(r"\s+", " ", s) for line in files[path].splitlines() if len(s := line.strip()) > 3]
        lines = [s for s in lines if not s.startswith(("import ", "package "))]
        repeated: set[int] = set()
        for i in range(len(lines) - DUP_WINDOW + 1):
            where, at = first.setdefault(tuple(lines[i:i + DUP_WINDOW]), (path, i))
            if where != path or i - at >= DUP_WINDOW:
                repeated.update(range(i, i + DUP_WINDOW))
        total += len(repeated)
    return total


def unused(files: list[str], code: dict[str, str]) -> list[str]:
    """Deklarace a texty, jejichž jméno se v repozitáři vyskytuje jen jednou: tam, kde jsou deklarované."""
    words: collections.Counter[str] = collections.Counter()
    for text in code.values():
        words.update(re.findall(r"\w+", re.sub(r"(?m)^import .*$", "", text)))
    for path in files:
        if path.endswith((".xml", ".pro", ".kts")) and "baseline" not in path and "verification-metadata" not in path:
            text = (ROOT / path).read_text(encoding="utf-8")
            words.update(re.findall(r"\w+", re.sub(r'<(?:string|plurals)\s+name="\w+"', "", text)))
    found = []
    for path, text in code.items():
        if kind(path) != "main":
            continue
        for m in DECLARATION.finditer(text):
            name = m.group(2)
            if "override" not in m.group(1) and words[name] == 1:
                found.append(f"{path}:{name}")
    strings = ROOT / "app/src/main/res/values"
    for xml in sorted(strings.glob("*.xml")):
        for name in re.findall(r'<(?:string|plurals)\s+name="(\w+)"', xml.read_text(encoding="utf-8")):
            if words[name] == 0:
                found.append(f"{xml.relative_to(ROOT)}:{name}")
    return sorted(set(found))


def measure() -> dict:
    files = tracked()
    code = {p: strip_comments((ROOT / p).read_text(encoding="utf-8")) for p in files if p.endswith(".kt") and kind(p)}
    size = {p: sum(1 for line in t.splitlines() if line.strip()) for p, t in code.items()}
    modules: collections.Counter[str] = collections.Counter()
    for p, n in size.items():
        modules[f"{p.split('/src/')[0]}:{kind(p)}"] += n
    return {
        "lines": dict(sorted(modules.items())),
        "duplicated": {k: duplicated({p: t for p, t in code.items() if kind(p) == k}) for k in ("main", "test")},
        "long_files": {p: n for p, n in sorted(size.items()) if n > MAX_FILE},
        "unused": unused(files, code),
    }


def with_headroom(value: int) -> int:
    return value + max(20, round(value * HEADROOM))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--update", action="store_true", help="snížit limity podle skutečnosti")
    group.add_argument("--raise", dest="reason", metavar="DŮVOD", help="zvýšit překročené limity a zapsat důvod")
    args = parser.parse_args()
    if args.reason is not None and len(args.reason.strip()) < 10:
        parser.error("napište důvod, proč kód musí narůst")

    now = measure()
    budget = json.loads(BUDGET.read_text(encoding="utf-8")) if BUDGET.is_file() else {}
    first = not budget
    problems: list[str] = []
    raised: list[str] = []

    for section in ("lines", "duplicated", "long_files"):
        limits = budget.setdefault(section, {})
        for key, value in now[section].items():
            limit = limits.get(key, 0 if section != "long_files" else MAX_FILE)
            target = with_headroom(value)
            if value > limit:
                problems.append(f"{section} {key}: {value}, limit {limit} (o {value - limit} víc)")
                if first or args.reason:
                    limits[key] = target
                    raised.append(f"{section} {key}")
            elif args.update and target < limit:
                limits[key] = target
        if args.update or args.reason or first:
            for key in set(limits) - set(now[section]):
                del limits[key]
            budget[section] = dict(sorted(limits.items()))

    allowed = budget.setdefault("unused_allowed", now["unused"] if first else [])
    dead = [u for u in now["unused"] if u not in allowed]
    if args.update:
        budget["unused_allowed"] = [u for u in allowed if u in now["unused"]]

    if raised and args.reason:
        budget["last_raise"] = {"reason": args.reason.strip(), "limits": raised}
    if first or args.update or args.reason:
        BUDGET.write_text(json.dumps(budget, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        problems = []

    for problem in problems:
        print(f"✕ {problem}")
    for item in dead:
        print(f"✕ nepoužívané: {item} (smažte, nebo přidejte do unused_allowed)")
    if problems:
        print("Nejdřív hledejte, co jde zkrátit nebo sloučit. Když kód opravdu musí narůst: "
              'scripts/code_budget.py --raise "důvod".')
    if not problems and not dead:
        total = {k: sum(n for key, n in now["lines"].items() if key.endswith(k)) for k in ("main", "test")}
        print(f"✓ Velikost kódu v pořádku: aplikace {total['main']} řádků, testy {total['test']} řádků.")
    return 1 if problems or dead else 0


if __name__ == "__main__":
    sys.exit(main())
