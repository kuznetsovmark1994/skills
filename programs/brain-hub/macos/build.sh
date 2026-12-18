#!/bin/bash
set -euo pipefail

if [[ $# != 1 || -e "$1/Brain Hub.app" ]]; then
    echo 'Usage: build.sh <output directory without an existing Brain Hub.app>' >&2
    exit 2
fi

source_directory="$(cd -- "$(dirname -- "$0")" && pwd -P)"
mkdir -p -- "$1"
output_directory="$(cd -- "$1" && pwd -P)"
stage="$(mktemp -d "$output_directory/.brain-hub.XXXXXXXX")"
trap 'rm -rf -- "$stage"' EXIT
app="$stage/Brain Hub.app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$source_directory/Info.plist" "$app/Contents/Info.plist"
cp "$source_directory/uploader.py" "$app/Contents/Resources/uploader.py"
cp "$source_directory/BrainHub.swift" "$stage/main.swift"
plutil -lint "$app/Contents/Info.plist"
xcrun swiftc -swift-version 6 -warnings-as-errors -O \
    -module-cache-path "$stage/cache" \
    -o "$app/Contents/MacOS/Brain Hub" "$stage/main.swift" \
    "$source_directory/AudioRecorder.swift" "$source_directory/RecordingStorage.swift" \
    "$source_directory/ProxyHealth.swift"
python3 "$source_directory/tests/test_proxy_failover.py"
codesign --sign - --force "$app"
codesign --verify --strict "$app"
mv -n -- "$app" "$output_directory/Brain Hub.app"
[[ ! -d "$app" ]]
echo "$output_directory/Brain Hub.app"
