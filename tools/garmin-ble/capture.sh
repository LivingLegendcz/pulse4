#!/usr/bin/env bash
# Záznam Bluetooth provozu mezi telefonem a Garmin hodinkami (Android HCI snoop log) a jeho rozbor.
#
# Použití (telefon připojený přes USB s povoleným laděním USB):
#   tools/garmin-ble/capture.sh start     # zapne HCI snoop log a restartuje Bluetooth
#   ... na telefonu proveďte synchronizaci (Garmin Connect nebo pulse4) ...
#   tools/garmin-ble/capture.sh stop      # stáhne log, vypne snoop a vypíše dekódované zprávy GFDI
#
# Výstup: captures/garmin-<čas>/btsnoop_hci.log a decoded.txt. Záznam obsahuje vaše zdravotní data
# (FIT soubory z hodinek) a identifikátory hodinek: nesdílejte ho veřejně, posílejte jen vývojáři.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ADB="${ADB:-adb}"
OUT_ROOT="${OUT_ROOT:-$ROOT/captures}"

need_device() {
    "$ADB" get-state >/dev/null 2>&1 || { echo "Telefon není připojený (adb devices)." >&2; exit 1; }
}

toggle_bt() {
    "$ADB" shell cmd bluetooth_manager disable >/dev/null 2>&1 || "$ADB" shell svc bluetooth disable >/dev/null 2>&1 || true
    sleep 3
    "$ADB" shell cmd bluetooth_manager enable >/dev/null 2>&1 || "$ADB" shell svc bluetooth enable >/dev/null 2>&1 || true
    sleep 3
}

case "${1:-}" in
start)
    need_device
    # Android 10+: režim snoop logu „full“ (nefiltrovaný, jinak se zahodí data ATT). Starší: nastavení secure.
    "$ADB" shell setprop persist.bluetooth.btsnooplogmode full >/dev/null 2>&1 || true
    "$ADB" shell settings put secure bluetooth_hci_log 1 >/dev/null 2>&1 || true
    echo "HCI snoop log zapnut. Restartuji Bluetooth…"
    toggle_bt
    echo "Hotovo. Teď na telefonu proveďte synchronizaci s hodinkami a pak spusťte: $0 stop"
    echo "Pokud zapnutí neprošlo, zapněte ručně: Možnosti pro vývojáře → Protokol Bluetooth HCI snoop → Povoleno, a vypněte/zapněte Bluetooth."
    ;;
stop)
    need_device
    dir="$OUT_ROOT/garmin-$(date +%Y%m%d-%H%M%S)"
    mkdir -p "$dir"
    echo "Stahuji bugreport (trvá 1–3 minuty)…"
    "$ADB" bugreport "$dir/bugreport.zip" >/dev/null
    entry="$(unzip -Z1 "$dir/bugreport.zip" | grep -E 'btsnoop_hci\.log$' | head -1 || true)"
    if [ -z "$entry" ]; then
        # Některé telefony log v bugreportu nemají; zkusit přímou cestu (jen s rootem nebo na emulátoru).
        "$ADB" pull /data/misc/bluetooth/logs/btsnoop_hci.log "$dir/btsnoop_hci.log" 2>/dev/null \
            || { echo "btsnoop_hci.log v bugreportu není. Zkontrolujte, že byl snoop log zapnutý a Bluetooth restartován." >&2; exit 2; }
    else
        unzip -p "$dir/bugreport.zip" "$entry" > "$dir/btsnoop_hci.log"
    fi
    rm -f "$dir/bugreport.zip" # bugreport obsahuje mnoho dalších osobních dat, necháváme jen snoop log
    "$ADB" shell setprop persist.bluetooth.btsnooplogmode disabled >/dev/null 2>&1 || true
    "$ADB" shell settings put secure bluetooth_hci_log 0 >/dev/null 2>&1 || true
    echo "Rozbor záznamu…"
    (cd "$ROOT" && ./gradlew -q :garmin-ble:decodeCapture -Pcapture="$dir/btsnoop_hci.log" -Pout="$dir/decoded.txt")
    echo "Hotovo: $dir/decoded.txt"
    tail -20 "$dir/decoded.txt"
    ;;
decode)
    file="${2:?Použití: $0 decode <btsnoop_hci.log | záznam.gfdilog>}"
    (cd "$ROOT" && ./gradlew -q :garmin-ble:decodeCapture -Pcapture="$(realpath "$file")")
    ;;
*)
    sed -n '2,12p' "$0"
    exit 1
    ;;
esac
