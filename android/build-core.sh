#!/bin/sh
# Rebuild the Go core into app/libs/layercore.aar (gitignored; run before Gradle).
set -e
cd "$(dirname "$0")/../core"
export PATH="$PATH:$(go env GOPATH)/bin"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}"
mkdir -p ../android/app/libs
gomobile bind -target=android/arm64 -androidapi 26 -javapkg dev.mandel.layer.core -o ../android/app/libs/layercore.aar ./mobile
rm -f ../android/app/libs/layercore-sources.jar
