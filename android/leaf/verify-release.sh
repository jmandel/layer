#!/usr/bin/env bash
# Run after :leaf:assembleRelease, once per ABI. Preserve verified variants outside outputs/apk.
set -euo pipefail
cd "$(dirname "$0")"
abi=${1:-arm64-v8a}
case "$abi" in
    arm64-v8a|x86_64) ;;
    *) echo 'Expected arm64-v8a or x86_64' >&2; exit 2 ;;
esac
tools="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}/build-tools/36.0.0"
apk=build/outputs/apk/release/leaf-release.apk
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

"$tools/apksigner" verify --verbose --print-certs "$apk" > "$tmp/signature"
grep 'v3 scheme.*true' "$tmp/signature"
grep 'certificate SHA-256 digest' "$tmp/signature"
"$tools/zipalign" -c -P 16 4 "$apk"
unzip -Z1 "$apk" | grep '^lib/.*\.so$' > "$tmp/libs"
grep -qxF "lib/$abi/libpdfium.so" "$tmp/libs"
while read -r library; do
    [[ "$library" == lib/"$abi"/* ]]
    unzip -p "$apk" "$library" > "$tmp/library.so"
    readelf -lW "$tmp/library.so" | awk '
        $1=="LOAD" { found=1; if ($NF!="0x4000" && $NF!="0x10000") exit 1 }
        END { if (!found) exit 1 }
    '
    echo "16 KB aligned · $library"
done < "$tmp/libs"
# Readium uses interface simple names as keys. A collision silently loses services.
for service in CacheService ContentProtectionService CoverService LocatorService PositionsService \
    content.ContentService search.SearchService; do
    type="org.readium.r2.shared.publication.services.$service"
    grep -Fqx "$type -> $type:" build/outputs/mapping/release/mapping.txt || {
        echo "Missing R8 service identity: $type" >&2
        exit 1
    }
done
echo "Readium service identities verified"
mkdir -p build/verified
cp "$apk" "build/verified/leaf-$abi.apk"
sha256sum "build/verified/leaf-$abi.apk"
