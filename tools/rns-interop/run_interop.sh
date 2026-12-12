#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
AUTO_CLEAN_WORKDIR=0
if [[ -n "${1:-}" ]]; then
  WORK_DIR="$1"
  case "$WORK_DIR" in
    /|"$HOME"|"$ROOT_DIR")
      echo "Refusing unsafe WORK_DIR: $WORK_DIR" >&2
      exit 1
      ;;
  esac
  rm -rf "$WORK_DIR"
  mkdir -p "$WORK_DIR/out"
else
  WORK_DIR="$(mktemp -d -t pulse4-rns-interop.XXXXXX)"
  AUTO_CLEAN_WORKDIR=1
  mkdir -p "$WORK_DIR/out"
fi
PORT="${INTEROP_PORT:-42429}"
KEEPALIVE_SECS="${KEEPALIVE_TEST_SECS:-50}"
VENV="${RNS_VENV:-/tmp/rnsvenv}"
SEED_HEX="0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"

if [[ ! -x "$VENV/bin/python" ]]; then
  echo "Missing Python venv at $VENV (expected rns==1.6.2, lxmf==1.3.2)" >&2
  exit 1
fi

# Lokální toolchain z .tools/ (viz CLAUDE.md), jinak to, co je v prostředí (CI: setup-java).
if [[ -z "${JAVA_HOME:-}" && -d "$ROOT_DIR/.tools/jdk-17" ]]; then
  export JAVA_HOME="$ROOT_DIR/.tools/jdk-17"
fi
if [[ -z "${ANDROID_HOME:-}" && -d "$ROOT_DIR/.tools/android-sdk" ]]; then
  export ANDROID_HOME="$ROOT_DIR/.tools/android-sdk"
fi
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
# INTEROP_GRADLE_ARGS: v CI prázdné (stáhne závislosti), lokálně výchozí --offline.
read -r -a GRADLE_ARGS <<< "${INTEROP_GRADLE_ARGS---offline}"
flock /tmp/pulse4-gradle.lock "$ROOT_DIR/gradlew" "${GRADLE_ARGS[@]}" :rns-core:jar >/dev/null

# Verze knihoven čteme z gradle/libs.versions.toml (s fallbackem na nejnovější jar v cache),
# aby budoucí upgrade Kotlinu, coroutines nebo commons-compress skript nerozbil.
read_toml_ver() {
  sed -nE "s/^$1[[:space:]]*=[[:space:]]*\"([^\"]+)\".*/\1/p" "$ROOT_DIR/gradle/libs.versions.toml" | head -n1
}
# Zdrojové a javadoc jary (stahuje je IDE) do classpath nepatří: ve stejné složce verze
# by je `head -n1` mohl vybrat místo binárního jaru a kompilace harnessu by selhala.
find_cached_jar() {
  local base="$HOME/.gradle/caches/modules-2/files-2.1/$1"
  local ver="$2"
  local pattern="$3"
  local hit=""
  if [[ -n "$ver" && -d "$base/$ver" ]]; then
    hit="$(find "$base/$ver" -name "$pattern" ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | head -n1 || true)"
  fi
  if [[ -z "$hit" && -d "$base" ]]; then
    hit="$(find "$base" -name "$pattern" ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | sort -V | tail -n1 || true)"
  fi
  printf '%s' "$hit"
}

KOTLIN_VER="$(read_toml_ver kotlin)"
COMMONS_COMPRESS_VER="$(read_toml_ver commons-compress)"
COROUTINES_VER="$(read_toml_ver coroutines)"

RNS_CORE_JAR="$ROOT_DIR/rns-core/build/libs/rns-core.jar"
BCPROV_JAR="$(find_cached_jar "org.bouncycastle/bcprov-jdk18on" "$(read_toml_ver bouncycastle)" "bcprov-jdk18on-*.jar")"
COMMONS_COMPRESS_JAR="$(find_cached_jar "org.apache.commons/commons-compress" "$COMMONS_COMPRESS_VER" "commons-compress-*.jar")"
KOTLIN_STDLIB="$(find_cached_jar "org.jetbrains.kotlin/kotlin-stdlib" "$KOTLIN_VER" "kotlin-stdlib-*.jar")"
if [[ -z "$KOTLIN_STDLIB" ]]; then
  KOTLIN_STDLIB="$(find "$HOME/.gradle" -name "kotlin-stdlib-2.*.jar" ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | sort -V | tail -n1 || true)"
fi

if command -v kotlinc >/dev/null 2>&1; then
  kotlinc "$ROOT_DIR/tools/rns-interop/InteropHarness.kt" \
    -cp "$RNS_CORE_JAR:$BCPROV_JAR:$COMMONS_COMPRESS_JAR:$KOTLIN_STDLIB" \
    -d "$WORK_DIR/out"
else
  KOTLIN_COMPILER_JAR="$(find_cached_jar "org.jetbrains.kotlin/kotlin-compiler-embeddable" "$KOTLIN_VER" "kotlin-compiler-embeddable-*.jar")"
  KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_JAR:"
  KOTLIN_COMPILER_CP+="$(find_cached_jar "org.jetbrains.kotlin/kotlin-reflect" "$KOTLIN_VER" "kotlin-reflect-*.jar"):"
  KOTLIN_COMPILER_CP+="$(find_cached_jar "org.jetbrains.kotlin/kotlin-script-runtime" "$KOTLIN_VER" "kotlin-script-runtime-*.jar"):"
  # trove4j potřebovaly jen starší kompilátory; v Kotlinu 2.x v cache být nemusí.
  KOTLIN_COMPILER_CP+="$(find "$HOME/.gradle/caches/modules-2/files-2.1/org.jetbrains.intellij.deps/trove4j" -name "*.jar" 2>/dev/null | head -n1 || true):"
  KOTLIN_COMPILER_CP+="$(find_cached_jar "org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm" "$COROUTINES_VER" "kotlinx-coroutines-core-jvm-*.jar"):"
  KOTLIN_COMPILER_CP+="$(find "$HOME/.gradle/caches/modules-2/files-2.1/org.jetbrains/annotations" -name "*.jar" 2>/dev/null | sort -V | tail -n1 || true):"
  KOTLIN_COMPILER_CP+="$KOTLIN_STDLIB"
  "$JAVA_BIN" -cp "$KOTLIN_COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    "$ROOT_DIR/tools/rns-interop/InteropHarness.kt" \
    -cp "$RNS_CORE_JAR:$BCPROV_JAR:$COMMONS_COMPRESS_JAR:$KOTLIN_STDLIB" \
    -d "$WORK_DIR/out" \
    -no-stdlib
fi

"$VENV/bin/python" "$ROOT_DIR/tools/rns-interop/node.py" "$WORK_DIR/node" "$PORT" "$SEED_HEX" > "$WORK_DIR/node.stdout" 2>&1 &
NODE_PID=$!
trap 'kill $NODE_PID 2>/dev/null || true' EXIT

for _ in $(seq 1 40); do
  if [[ -f "$WORK_DIR/node/info.json" ]]; then break; fi
  sleep 0.25
done

if [[ ! -f "$WORK_DIR/node/info.json" ]]; then
  echo "node.py failed to start:" >&2
  cat "$WORK_DIR/node.stdout" >&2
  exit 1
fi

read -r PROP_DEST RESTRICTED_PROP_DEST SMALL_LIMIT_PROP_DEST ALICE_PUB ALICE_DEST BOB_PUB BOB_DEST PY_TID PY_LARGE_TID PY_MULTI_TID PY_MULTI_SHA256 STAMP_COST STAMP_FLEX < <("$VENV/bin/python" -c '
import json, sys
d = json.load(open(sys.argv[1]))
print(d["prop_dest"], d["restricted_prop_dest"], d["small_limit_prop_dest"], d["alice_pub"], d["alice_lxmf_dest"], d["bob_pub"], d["bob_lxmf_dest"], d["py_to_kt_tid"], d["py_large_kt_tid"], d["py_multi_kt_tid"], d["py_multi_kt_sha256"], d["stamp_cost"], d["stamp_flex"])
' "$WORK_DIR/node/info.json")

"$JAVA_BIN" -cp "$WORK_DIR/out:$RNS_CORE_JAR:$BCPROV_JAR:$COMMONS_COMPRESS_JAR:$KOTLIN_STDLIB" \
  interop.InteropHarnessKt \
  "$PORT" "$SEED_HEX" "$PROP_DEST" "$ALICE_PUB" "$ALICE_DEST" "$PY_TID" "$STAMP_COST" "$STAMP_FLEX" "$KEEPALIVE_SECS" "$BOB_PUB" "$BOB_DEST" "$RESTRICTED_PROP_DEST" "$PY_LARGE_TID" "$PY_MULTI_TID" "$PY_MULTI_SHA256" "$SMALL_LIMIT_PROP_DEST"

sleep 1
"$VENV/bin/python" -c '
import json, sys
d = json.load(open(sys.argv[1]))
msgs = d.get("kt_to_py", [])
assert any(m.get("sig_valid") and m.get("content") == "hello from kotlin rns-core" for m in msgs), f"Missing verified kt->py msg: {msgs}"
assert not any(m.get("title") == "bad-stamp-resource" for m in msgs), f"Bad-stamp Resource deposit was unexpectedly stored: {msgs}"
small_entries = d.get("small_limit_entries", {})
assert len(small_entries) == 0, f"Over-limit deposit was unexpectedly stored on small-limit PN: {small_entries}"
print("[2b] PASS: Kotlin -> Python LXMF message verified on PN (bad-stamp & over-limit Resources rejected):", msgs)
direct_msgs = d.get("direct_kt_to_py", [])
assert any(m.get("sig_valid") and m.get("content_len") == 16384 for m in direct_msgs), f"Missing verified 16KB kt->py Resource LXMF msg: {direct_msgs}"
assert any(m.get("sig_valid") and m.get("content_len") == 1250000 for m in direct_msgs), f"Missing verified 1.2MB multi-segment kt->py Resource LXMF msg: {direct_msgs}"
assert any(m.get("sig_valid") and m.get("title") == "trigger-malformed-adv" for m in direct_msgs), f"Missing trigger-malformed-adv msg: {direct_msgs}"
print("[5a] PASS: Kotlin -> Python 16KB + 1.2MB multi-segment LXMF via RNS.Resource verified:", direct_msgs)
info = json.load(open(sys.argv[2]))
announces = d.get("announces", [])
assert info["kotlin_lxmf_dest"] in announces, f"Stamped Kotlin announce was not accepted by RNS {info['rns']}: {announces}"
assert info["unstamped_lxmf_dest"] not in announces, f"Unstamped announce was accepted, stamp enforcement is off: {announces}"
print("[0] PASS: RNS", info["rns"], "accepted the stamped Kotlin announce and dropped the unstamped one")
' "$WORK_DIR/node/entries.json" "$WORK_DIR/node/info.json"

echo "ALL INTEROP CHECKS PASSED"
