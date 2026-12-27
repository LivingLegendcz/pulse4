#!/usr/bin/env python3
"""Připraví mapový styl, ikony a písma OpenFreeMap do assets aplikace, aby si je telefon nestahoval.

Vstup: naklonované repozitáře hyperknot/openfreemap-styles a maplibre/demotiles (písma Noto Sans).
    python3 -I tools/map-style/prepare.py <openfreemap-styles> <demotiles>
"""
import json
import pathlib
import shutil
import sys

STYLES = {"bright": "light", "dark": "dark"}
FONTS = {"Noto Sans Regular": "regular", "Noto Sans Bold": "bold"}
# Latinka včetně češtiny a vietnamštiny, řečtina, azbuka, interpunkce, znaky jako № a ™. Ostatní rozsahy doplní
# aplikace prázdné (OfflineMaps.fontDir), bez nich by mapa nenakreslila žádný popisek z celé dlaždice.
RANGES = ["0-255", "256-511", "512-767", "768-1023", "1024-1279", "7680-7935", "8192-8447", "8448-8703"]
LOCAL_NAME = ["coalesce", ["get", "name"], ["get", "name_en"]]


def local_names(value):
    if value == ["coalesce", ["get", "name_en"], ["get", "name"]]:
        return LOCAL_NAME
    return [local_names(v) for v in value] if isinstance(value, list) else value


def style(source: pathlib.Path) -> dict:
    layers = []
    for layer in json.loads(source.read_text())["layers"]:
        if layer.get("source") == "ne2_shaded":
            continue  # stínovaný reliéf jen pro pohled na celé státy; další dlaždice navíc
        layout = layer.get("layout", {})
        if "text-field" in layout:
            layout["text-field"] = local_names(layout["text-field"])
        if "text-font" in layout:
            layout["text-font"] = [FONTS["Noto Sans Bold" if "Bold" in layout["text-font"][0] else "Noto Sans Regular"]]
        layers.append(layer)
    return {"version": 8, "sprite": "asset://maps/ofm", "layers": layers}


def main() -> None:
    styles, fonts = (pathlib.Path(p) for p in sys.argv[1:3])
    out = pathlib.Path(__file__).resolve().parents[2] / "app/src/main/assets/maps"
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir(parents=True)
    for name, target in STYLES.items():
        text = json.dumps(style(styles / "styles" / name / "style.json"), ensure_ascii=False, separators=(",", ":"))
        (out / f"{target}.json").write_text(text + "\n")
    shutil.copy(styles / "LICENSE.md", out / "LICENSE.md")
    for icon in (styles / "sprites/sprites/ofm_f384").glob("ofm*"):
        shutil.copy(icon, out / icon.name)
    for name, target in FONTS.items():
        (out / "fonts" / target).mkdir(parents=True)
        for r in RANGES:
            shutil.copy(fonts / "font" / name / f"{r}.pbf", out / "fonts" / target / f"{r}.pbf")
    shutil.copy(fonts / "font/Noto Sans Regular/LICENSE.md", out / "fonts/LICENSE.md")


if __name__ == "__main__":
    main()
