#!/usr/bin/env bash
# Projde všechny obrazovky běžící debug aplikace a vypíše uříznuté, zkrácené a rozpadlé texty.
# Použití: tools/text-audit/run.sh LABEL ŠÍŘKAxVÝŠKA DPI PÍSMO cs-CZ|en-US [mělce|hluboce] [regex obrazovek]
# Příklad: tools/text-audit/run.sh maly-nejvetsi-cs 720x1280 360 1.3 cs-CZ hluboce
# Potřebuje emulátor nebo telefon s Androidem 10+ a adb root (kvůli jazyku). Spouští se ručně, ne v CI.
set -euo pipefail
label=$1 size=$2 density=$3 font=$4 locale=$5 mode=${6:-mělce} only=${7:-}
app=app.pulse4
out=files/text-audit/$label.txt
# run-as jde jen u laditelného balíčku; na emulátoru s adb root stačí přímá cesta.
in_app() { adb shell "run-as $app $1 $out 2>/dev/null || $1 /data/data/$app/$out 2>/dev/null"; }
adb shell wm size "$size"
adb shell wm density "$density"
adb shell settings put system font_scale "$font"
# Uložený výběr jazyka (system_locales) má přednost před vlastností systému, proto se mění obojí.
if [ "$(adb shell settings get system system_locales | tr -d '\r')" != "$locale" ]; then
  adb root >/dev/null; adb wait-for-device
  # `start` vrací chybu, když systém nemá 32bitový zygote.
  adb shell "settings put system system_locales $locale; setprop persist.sys.locale $locale; stop; sleep 2; start || true"
  sleep 5
  until adb shell wm size 2>/dev/null | grep -q Physical; do sleep 3; done
  sleep 15
  until [ "$(adb shell getprop init.svc.bootanim | tr -d '\r')" = stopped ]; do sleep 3; done
fi
# Po restartu systému je displej zhasnutý a zamčený.
adb shell "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; svc power stayon true"
adb shell am force-stop $app
in_app "rm -f" || true
adb shell am start -W -n $app/.android.ui.MainActivity >/dev/null
sleep "${START_WAIT:-15}"
# Po restartu systému se domovská obrazovka spustí až po aplikaci a překryje ji.
adb shell am start -W -n $app/.android.ui.MainActivity >/dev/null 2>&1
sleep 3
args=(--es label "$label")
[ "$mode" = hluboce ] && args+=(--ez deep true)
[ -n "$only" ] && args+=(--es only "'$only'")
adb shell dumpsys activity activities | grep -m1 mGlobalConfig | grep -q "${locale/-/_}" || { echo "Systém neběží v jazyce $locale" >&2; exit 1; }
adb shell am broadcast -n $app/.android.debug.DebugCommandReceiver -a $app.debug.TEXT_AUDIT "${args[@]}" >/dev/null
until in_app cat | grep -q '^DONE'; do
  adb shell pidof $app >/dev/null || { echo "Aplikace během kontroly skončila" >&2; exit 1; }
  sleep 5
done
in_app cat
