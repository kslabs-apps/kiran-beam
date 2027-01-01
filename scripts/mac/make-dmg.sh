#!/bin/sh
# Makes the macOS disk image from the built (and signed) app, with an Applications link.
# System tools only.
#
#   desktop/mac/make-dmg.sh "<path>/Kiran Beam.app" <output.dmg>
set -eu
APP=${1:?app bundle}
DMG=${2:?output dmg}
NAME=$(basename "$APP" .app)
# Never ship a macOS bundle linked against Homebrew or /usr/local libraries (use Temurin 17).
BAD_DYLIBS=$(find "$APP" -type f -name '*.dylib' | sort | while IFS= read -r lib; do
    otool -L "$lib" | tail -n +2 | grep -E '/opt/homebrew/|/usr/local/' | while IFS= read -r ref; do
        echo "$lib -> $ref"
    done
done)
if [ -n "$BAD_DYLIBS" ]; then
    echo "ERROR: refusing to package bundle with non-system dylib links:" >&2
    echo "$BAD_DYLIBS" >&2
    exit 1
fi
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
ditto "$APP" "$STAGE/$NAME.app"
ln -s /Applications "$STAGE/Applications"
rm -f "$DMG"
# ULMO (LZMA) produces the smallest read-only disk image; requires macOS 10.15+ (Apple silicon Compose/Temurin 25 requires 11+).
hdiutil create -quiet -volname "$NAME" -srcfolder "$STAGE" -fs HFS+ -format ULMO -ov "$DMG"
hdiutil verify -quiet "$DMG"
echo "dmg: $DMG"
