#!/bin/bash
# Build and publish the standard Android release for every supported ABI.
# Experimental lower-minSdk builds are deliberately not published to the update channel.
set -euo pipefail
cd "$(dirname "$0")/.."

repository="JakeKing0001/yomu"
code=$(( ($(date +%s) - 1735689600) / 60 ))
notes="${1:-Aggiornamento di Yomu.}"
commit="$(git rev-parse HEAD)"
output="app/build/outputs/apk/release"
mkdir -p build

./gradlew :app:assembleRelease -PyomuMinSdk=26 -PyomuVersionCode="$code" --console=plain -q

assets=()
for abi in armeabi-v7a arm64-v8a x86 x86_64 universal; do
    apk="$output/app-$abi-release.apk"
    if [[ ! -s "$apk" ]]; then
        echo "Missing APK: $apk" >&2
        exit 1
    fi
    dest="build/yomu-$abi.apk"
    cp "$apk" "$dest"
    assets+=("$dest")
done

gh release create "android-v$code" "${assets[@]}" \
    --repo "$repository" \
    --target "$commit" \
    --title "Yomu per Android ($code)" \
    --notes "$notes" \
    --latest=false
echo "Published android-v$code"
