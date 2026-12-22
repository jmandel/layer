#!/bin/sh
# Rebuild the Go core into app/libs/layercore.aar, and fetch the speech library
# next to it (both gitignored; run before Gradle).
set -e
cd "$(dirname "$0")/../core"
export PATH="$PATH:$(go env GOPATH)/bin"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}"
export GOFLAGS="${GOFLAGS:+$GOFLAGS }-buildvcs=false"
GOMOBILE_TARGETS="${GOMOBILE_TARGETS:-android/arm64,android/amd64}"
mkdir -p ../android/app/libs
# The on-device speech library, which isn't on Maven.
sherpa=../android/app/libs/sherpa-onnx-2.0.4.aar
if [ ! -f "$sherpa" ]; then
  curl -fsSL --retry 3 -o "$sherpa.part" https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar
  echo "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc  $sherpa.part" | sha256sum -c -
  mv "$sherpa.part" "$sherpa"
fi
gomobile bind -target="$GOMOBILE_TARGETS" -androidapi 26 -trimpath -ldflags="-s -w" -javapkg dev.mandel.layer.core -o ../android/app/libs/layercore.aar ./mobile
rm -f ../android/app/libs/layercore-sources.jar
# The vault crypto (core/vaultmobile) for the apps with a vault, Pass and
# Codes: vault key, member identity, sealed values. Each app links it into
# its own process.
mkdir -p ../android/vault/libs
gomobile bind -target="$GOMOBILE_TARGETS" -androidapi 30 -trimpath -ldflags="-s -w" -javapkg dev.mandel.layer.vault.core -o ../android/vault/libs/vaultcore.aar ./vaultmobile
rm -f ../android/vault/libs/vaultcore-sources.jar
