#!/usr/bin/env bash
# Spustí dva skutečné uzly se schránkou (two_mailboxes.py) a proti nim TwoMailboxesReferenceTest.
#   RNS_VENV=<venv s rns==1.6.2 a lxmf==1.3.2> tools/rns-interop/run_two_mailboxes.sh [další argumenty Gradlu]
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PY="${RNS_VENV:-/tmp/rnsvenv}/bin/python"
SENDER_PORT="${SENDER_PORT:-42441}"
RECIPIENT_PORT="${RECIPIENT_PORT:-42442}"
WORK="$(mktemp -d -t pulse4-two-mailboxes.XXXXXX)"
PIDS=()
cleanup() {
  kill "${PIDS[@]}" 2>/dev/null || true
  rm -rf "$WORK"
}
trap cleanup EXIT

"$PY" "$ROOT_DIR/tools/rns-interop/two_mailboxes.py" "$WORK/sender" "$SENDER_PORT" > "$WORK/sender.out" 2>&1 &
PIDS+=($!)
"$PY" "$ROOT_DIR/tools/rns-interop/two_mailboxes.py" "$WORK/recipient" "$RECIPIENT_PORT" "$SENDER_PORT" > "$WORK/recipient.out" 2>&1 &
PIDS+=($!)
for _ in $(seq 1 80); do
  [[ -f "$WORK/sender/info.json" && -f "$WORK/recipient/info.json" ]] && break
  sleep 0.25
done
if [[ ! -f "$WORK/sender/info.json" || ! -f "$WORK/recipient/info.json" ]]; then
  cat "$WORK"/*.out >&2
  exit 1
fi
cat "$WORK"/*/info.json; echo

mailbox() { "$PY" -c 'import json, sys; print(json.load(open(sys.argv[1]))["mailbox"])' "$WORK/$1/info.json"; }
cat > "$WORK/nodes.properties" <<P
sender.port=$SENDER_PORT
sender.mailbox=$(mailbox sender)
sender.dir=$WORK/sender
recipient.port=$RECIPIENT_PORT
recipient.mailbox=$(mailbox recipient)
recipient.dir=$WORK/recipient
P
cd "$ROOT_DIR"
PULSE4_TWO_MAILBOXES="$WORK/nodes.properties" flock /tmp/pulse4-gradle.lock ./gradlew "$@" \
  :app:testDebugUnitTest --rerun --tests '*TwoMailboxesReferenceTest'
