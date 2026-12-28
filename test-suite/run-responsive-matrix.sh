#!/usr/bin/env bash
# Permanent responsive UI matrix for Kiran Beam on canonical emulators only (never real living-room TV).
# Holds KS-Suite/scripts/ks-lock.sh --device emulator for the full emulator phase, resets
# wm size/density/font_scale/rotation on EXIT, and uninstalls DEV APKs afterward.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
LOCK="${KS_LOCK:-/Users/kumarsumit/Downloads/work/Github/coding.kumarsumit@gmail.com/Projects/KS Project/KS-Suite/scripts/ks-lock.sh}"
OUT="${KS_BEAM_MATRIX_OUT:-$HOME/aiDevTest/beam-191-shots/matrix}"
mkdir -p "$OUT"

if [ "${1:-}" != "--under-emulator-lock" ]; then
  ANDROID_HOME="$SDK" "$LOCK" --build --timeout 900 -- \
    "$ROOT/gradlew" --no-daemon -PksVariant=dev :mobile:android:assembleDebug :tv:google-tv:assembleDebug
  exec "$LOCK" --device emulator --timeout 1800 -- "$0" --under-emulator-lock
fi

SERIAL="emulator-5554"
EMU_PID=""

cleanup() {
  if [ -n "$EMU_PID" ] || "$ADB" -s "$SERIAL" get-state >/dev/null 2>&1; then
    "$ADB" -s "$SERIAL" shell wm size reset >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell wm density reset >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell settings put system font_scale 1.0 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell settings put system accelerometer_rotation 1 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell settings put system user_rotation 0 >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" uninstall com.ks.beam.dev >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
    if [ -n "$EMU_PID" ]; then wait "$EMU_PID" >/dev/null 2>&1 || true; fi
  fi
}
trap cleanup EXIT

boot_avd() {
  local avd="$1"
  "$EMULATOR" -avd "$avd" -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect >/tmp/beam-emu-"$avd".log 2>&1 &
  EMU_PID=$!
  "$ADB" -s "$SERIAL" wait-for-device
  for _ in $(seq 1 90); do
    if [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
      sleep 2
      return 0
    fi
    sleep 2
  done
  echo "ERROR: emulator $avd did not boot in time" >&2
  return 1
}

check_dump() {
  local xml="$1" width="$2" height="$3" dpi="$4" label="$5"
  python3 - "$xml" "$width" "$height" "$dpi" "$label" <<'PY'
import re, sys, xml.etree.ElementTree as ET
xml_path, w, h, dpi, label = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]), sys.argv[5]
min_px = 47.0 * dpi / 160.0
tree = ET.parse(xml_path)
nodes = []
for el in tree.iter("node"):
    if el.attrib.get("package") != "com.ks.beam.dev":
        continue
    if el.attrib.get("clickable") != "true":
        continue
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.attrib.get("bounds", ""))
    if not m:
        continue
    l, t, r, b = map(int, m.groups())
    if r <= l or b <= t:
        continue
    nodes.append((l, t, r, b, el.attrib.get("text") or el.attrib.get("content-desc") or el.attrib.get("class")))
if not nodes:
    raise SystemExit(f"FAIL {label}: no clickable nodes found for com.ks.beam.dev")
for l, t, r, b, name in nodes:
    if l < -2 or r > w + 2 or t < -2 or b > h + 2:
        raise SystemExit(f"FAIL {label}: clipped out of {w}x{h}: {name} [{l},{t}][{r},{b}]")
    if (b - t) < min_px:
        raise SystemExit(f"FAIL {label}: height {b-t}px < 48dp ({min_px:.1f}px): {name}")
print(f"PASS {label}: {len(nodes)} clickable targets checked")
PY
}

PHONE_APK="$ROOT/mobile/android/build/outputs/apk/debug/android-debug.apk"
TV_APK="$ROOT/tv/google-tv/build/outputs/apk/debug/google-tv-debug.apk"

# 1. Phone/tablet matrix on ks-phone-36
boot_avd "ks-phone-36"
"$ADB" -s "$SERIAL" install -r "$PHONE_APK"
"$ADB" -s "$SERIAL" shell settings put system accelerometer_rotation 0

SIZES=(
  "360x640dp:720x1280:320"
  "360x800dp:720x1600:320"
  "393x852dp:1080x2340:440"
  "412x915dp:1080x2400:420"
  "pixel11:1080x2424:420"
  "idea-tab-pro:1840x2944:340"
)

for entry in "${SIZES[@]}"; do
  IFS=: read -r name sz dpi <<< "$entry"
  IFS=x read -r w h <<< "$sz"
  "$ADB" -s "$SERIAL" shell wm size "$sz"
  "$ADB" -s "$SERIAL" shell wm density "$dpi"
  for fs in 1.0 1.3; do
    "$ADB" -s "$SERIAL" shell settings put system font_scale "$fs"
    "$ADB" -s "$SERIAL" shell am start -W -S -n com.ks.beam.dev/com.ks.beam.android.MainActivity >/dev/null
    sleep 2
    xml="$OUT/phone-${name}-fs${fs}.xml"
    "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/window_dump.xml >/dev/null
    "$ADB" -s "$SERIAL" pull /sdcard/window_dump.xml "$xml" >/dev/null
    check_dump "$xml" "$w" "$h" "$dpi" "phone-$name-fs$fs"
    if [ "$name" = "pixel11" ] || [ "$name" = "idea-tab-pro" ]; then
      "$ADB" -s "$SERIAL" exec-out screencap -p > "$OUT/phone-${name}-fs${fs}.png"
    fi
  done
done

cleanup
EMU_PID=""

# 2. TV visual check on lumio-9-55in-tv14 (55" Android 14 Google TV)
boot_avd "lumio-9-55in-tv14"
"$ADB" -s "$SERIAL" install -r "$TV_APK"
"$ADB" -s "$SERIAL" shell am start -W -S -n com.ks.beam.dev/com.ks.beam.tv.ReceiverActivity >/dev/null
sleep 3
xml="$OUT/tv-lumio-55in.xml"
"$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/window_dump.xml >/dev/null
"$ADB" -s "$SERIAL" pull /sdcard/window_dump.xml "$xml" >/dev/null
check_dump "$xml" 1920 1080 320 "tv-lumio-9-55in-tv14"
"$ADB" -s "$SERIAL" exec-out screencap -p > "$OUT/tv-lumio-55in.png"
echo "RESPONSIVE MATRIX COMPLETE -> $OUT"
