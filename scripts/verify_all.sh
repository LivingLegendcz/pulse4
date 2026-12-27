#!/usr/bin/env bash
set -eo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [ -z "${JAVA_HOME:-}" ] && [ -d "$ROOT/.tools/jdk-17" ]; then
    export JAVA_HOME="$ROOT/.tools/jdk-17"
fi
if [ -z "${ANDROID_HOME:-}" ] && [ -d "$ROOT/.tools/android-sdk" ]; then
    export ANDROID_HOME="$ROOT/.tools/android-sdk"
fi

echo "========================================================================"
echo " 1/3: Code size budget and Project Unit Tests (:domain, :analytics, :sync, :app ...)"
echo "========================================================================"
python3 "$ROOT/scripts/check_public_repo.py"
python3 "$ROOT/scripts/code_budget.py"
./gradlew test :app:testDebugUnitTest

echo "========================================================================"
echo " 2/3: Assembling Debug APK"
echo "========================================================================"
./gradlew assembleDebug

echo "========================================================================"
echo " 3/3: Running Automated Performance & Frame Budget Regression Test"
echo "========================================================================"
./scripts/perf_test.sh

echo "========================================================================"
echo " ALL CHECKS PASSED: Unit Tests + Build + Performance Regression Budget!"
echo "========================================================================"
