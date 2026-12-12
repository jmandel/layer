#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
../gradlew -p .. :nightstand:assembleDebug
cp build/outputs/apk/debug/nightstand-debug.apk build/nightstand.apk
echo "built build/nightstand.apk"
