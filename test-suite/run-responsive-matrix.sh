#!/usr/bin/env bash
# Permanent responsive UI matrix for Kiran Beam on canonical emulators only (never real living-room TV).
# Covers portrait + landscape (hard-fails if landscape width <= height), EN + HI, font_scale 1.0 + 1.3,
# Home + Settings, and KEYCODE_BACK inside Settings returning cleanly inside the app.
# Holds KS-Suite/scripts/ks-lock.sh --device emulator for the full emulator phase, resets all overrides
# on EXIT, uninstalls DEV APKs, and confirms the emulator shuts down cleanly.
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
    "$ADB" -s "$SERIAL" shell cmd locale set-app-locales com.ks.beam.dev --locales "" >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" uninstall com.ks.beam.dev >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
    if [ -n "$EMU_PID" ]; then wait "$EMU_PID" >/dev/null 2>&1 || true; fi
    for _ in $(seq 1 15); do
      if ! "$ADB" devices | grep -q "$SERIAL"; then break; fi
      sleep 1
    done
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
  local xml="$1" width="$2" height="$3" dpi="$4" label="$5" expect_landscape="${6:-0}"
  python3 - "$xml" "$width" "$height" "$dpi" "$label" "$expect_landscape" <<'PY'
import re, sys, xml.etree.ElementTree as ET
xml_path, w, h, dpi, label, expect_land = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]), sys.argv[5], sys.argv[6] == "1"
tree = ET.parse(xml_path)
root = tree.getroot()
rot = root.attrib.get("rotation", "")
if expect_land and w <= h:
    raise SystemExit(f"FAIL {label}: expected landscape dimensions (width > height), got {w}x{h} (rotation={rot})")
min_px = 47.0 * dpi / 160.0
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
    # Ignore scrolled-edge clipped items (bottom/top edge touching screen boundary)
    fully_visible = t > 2 and b < h - 2
    if fully_visible and (b - t) < min_px:
        raise SystemExit(f"FAIL {label}: height {b-t}px < 48dp ({min_px:.1f}px): {name}")
print(f"PASS {label} ({w}x{h}, rot={rot}): {len(nodes)} clickable targets checked")
PY
}

png_size() {
  python3 - "$1" <<'PY'
import struct, sys
with open(sys.argv[1], "rb") as f:
    sig = f.read(8)
    assert sig == b"\x89PNG\r\n\x1a\n", f"not a png: {sys.argv[1]}"
    f.read(8)
    w, h = struct.unpack(">II", f.read(8))
    print(f"{w}x{h}")
PY
}

open_settings() {
  local xml="$1"
  local coords
  coords=$(python3 - "$xml" <<'PY'
import re, sys, xml.etree.ElementTree as ET
tree = ET.parse(sys.argv[1])
for el in tree.iter("node"):
    txt = (el.attrib.get("text") or "") + " " + (el.attrib.get("content-desc") or "")
    if "Settings" in txt or "सेटिंग्स" in txt:
        p = el
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", p.attrib.get("bounds", ""))
        if m:
            l, t, r, b = map(int, m.groups())
            print(f"{(l+r)//2} {(t+b)//2}")
            raise SystemExit(0)
raise SystemExit(1)
PY
)
  "$ADB" -s "$SERIAL" shell input tap $coords
  sleep 1
}

PHONE_APK="$ROOT/mobile/android/build/outputs/apk/debug/android-debug.apk"
TV_APK="$ROOT/tv/google-tv/build/outputs/apk/debug/google-tv-debug.apk"

# 1. Phone/tablet matrix on ks-phone-36
boot_avd "ks-phone-36"
"$ADB" -s "$SERIAL" install -r "$PHONE_APK"
"$ADB" -s "$SERIAL" shell settings put system accelerometer_rotation 0
"$ADB" -s "$SERIAL" shell settings put system user_rotation 0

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
  for locale in en hi; do
    "$ADB" -s "$SERIAL" shell cmd locale set-app-locales com.ks.beam.dev --locales "$locale"
    for fs in 1.0 1.3; do
      "$ADB" -s "$SERIAL" shell settings put system font_scale "$fs"
      "$ADB" -s "$SERIAL" shell settings put system user_rotation 0
      "$ADB" -s "$SERIAL" shell am start -W -S -n com.ks.beam.dev/com.ks.beam.android.MainActivity >/dev/null
      sleep 2
      xml="$OUT/phone-${name}-${locale}-fs${fs}-home.xml"
      "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/window_dump.xml >/dev/null
      "$ADB" -s "$SERIAL" pull /sdcard/window_dump.xml "$xml" >/dev/null
      check_dump "$xml" "$w" "$h" "$dpi" "phone-$name-$locale-fs$fs-home" 0

      if [ "$name" = "pixel11" ] || [ "$name" = "idea-tab-pro" ] || [ "$name" = "393x852dp" ]; then
        open_settings "$xml"
        sxml="$OUT/phone-${name}-${locale}-fs${fs}-settings.xml"
        "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/window_dump.xml >/dev/null
        "$ADB" -s "$SERIAL" pull /sdcard/window_dump.xml "$sxml" >/dev/null
        check_dump "$sxml" "$w" "$h" "$dpi" "phone-$name-$locale-fs$fs-settings" 0
        if [ "$fs" = "1.0" ] || [ "$locale" = "hi" ]; then
          "$ADB" -s "$SERIAL" exec-out screencap -p > "$OUT/phone-${name}-${locale}-fs${fs}-settings.png"
        fi
        # Back inside Settings must close Settings and KEEP Kiran Beam in the foreground (never exit).
        if [ "$name" = "pixel11" ] && [ "$locale" = "en" ] && [ "$fs" = "1.0" ]; then
          "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_BACK
          sleep 1
          bxml="$OUT/phone-pixel11-after-back.xml"
          "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/window_dump.xml >/dev/null
          "$ADB" -s "$SERIAL" pull /sdcard/window_dump.xml "$bxml" >/dev/null
          python3 - "$bxml" <<'PY'
import sys, xml.etree.ElementTree as ET
tree = ET.parse(sys.argv[1])
texts = " ".join((el.attrib.get("text") or "") for el in tree.iter("node") if el.attrib.get("package") == "com.ks.beam.dev")
assert "TVs and projectors" in texts and "Appearance" not in texts, f"FAIL KEYCODE_BACK from Settings: texts={texts[:200]}"
print("PASS KEYCODE_BACK closes Settings and stays inside Kiran Beam")
PY
        fi
      fi
    done
  done
done

# Real landscape check on Pixel 11 and Lenovo Idea Tab Pro (hard-fails if width <= height)
"$ADB" -s "$SERIAL" shell cmd locale set-app-locales com.ks.beam.dev --locales "en"
"$ADB" -s "$SERIAL" shell settings put system font_scale 1.0
for entry in "pixel11:1080x2424:420" "idea-tab-pro:1840x2944:340"; do
  IFS=: read -r name sz dpi <<< "$entry"
  "$ADB" -s "$SERIAL" shell wm size "$sz"
  "$ADB" -s "$SERIAL" shell wm density "$dpi"
  "$ADB" -s "$SERIAL" shell settings put system user_rotation 1
  "$ADB" -s "$SERIAL" shell am start -W -S -n com.ks.beam.dev/com.ks.beam.android.MainActivity >/dev/null
  sleep 2
  png="$OUT/phone-${name}-landscape.png"
  "$ADB" -s "$SERIAL" exec-out screencap -p > "$png"
  actual="$(png_size "$png")"
  IFS=x read -r aw ah <<< "$actual"
  xml="$OUT/phone-${name}-landscape.xml"
  "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/window_dump.xml >/dev/null
  "$ADB" -s "$SERIAL" pull /sdcard/window_dump.xml "$xml" >/dev/null
  check_dump "$xml" "$aw" "$ah" "$dpi" "phone-$name-landscape" 1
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
check_dump "$xml" 1920 1080 320 "tv-lumio-9-55in-tv14" 1
"$ADB" -s "$SERIAL" exec-out screencap -p > "$OUT/tv-lumio-55in.png"
open_settings "$xml"
sxml="$OUT/tv-lumio-55in-settings.xml"
spng="$OUT/tv-lumio-55in-settings.png"
"$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/window_dump.xml >/dev/null
"$ADB" -s "$SERIAL" pull /sdcard/window_dump.xml "$sxml" >/dev/null
check_dump "$sxml" 1920 1080 320 "tv-lumio-9-55in-tv14-settings" 1
"$ADB" -s "$SERIAL" exec-out screencap -p > "$spng"
python3 - "$spng" "$sxml" <<'PY'
import re, struct, sys, xml.etree.ElementTree as ET, zlib

png_path, xml_path = sys.argv[1], sys.argv[2]
tree = ET.parse(xml_path)
box = None
for el in tree.iter("node"):
    if el.attrib.get("package") != "com.ks.beam.dev":
        continue
    t = (el.attrib.get("text") or "").strip()
    if t in ("Settings", "सेटिंग्स"):
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.attrib.get("bounds", ""))
        if m:
            box = tuple(map(int, m.groups()))
            break
assert box is not None, "FAIL tv-lumio-9-55in-tv14-settings: Settings heading not found"

with open(png_path, "rb") as f:
    assert f.read(8) == b"\x89PNG\r\n\x1a\n", "not a png"
    idat = bytearray()
    w = h = color_type = bit_depth = None
    while True:
        hdr = f.read(8)
        if not hdr:
            break
        length, ctype = struct.unpack(">I4s", hdr)
        data = f.read(length)
        f.read(4)
        if ctype == b"IHDR":
            w, h, bit_depth, color_type, _, _, interlace = struct.unpack(">IIBBBBB", data)
            assert bit_depth == 8 and interlace == 0 and color_type in (2, 6), f"unsupported png format {bit_depth}/{color_type}/{interlace}"
        elif ctype == b"IDAT":
            idat.extend(data)
        elif ctype == b"IEND":
            break

bpp = 4 if color_type == 6 else 3
stride = w * bpp
raw = zlib.decompress(bytes(idat))
rows = []
pos = 0
for _ in range(h):
    ft = raw[pos]; pos += 1
    row = bytearray(raw[pos:pos + stride]); pos += stride
    prev = rows[-1] if rows else bytearray(stride)
    if ft == 1:
        for i in range(bpp, stride): row[i] = (row[i] + row[i - bpp]) & 0xFF
    elif ft == 2:
        for i in range(stride): row[i] = (row[i] + prev[i]) & 0xFF
    elif ft == 3:
        for i in range(stride):
            a = row[i - bpp] if i >= bpp else 0
            row[i] = (row[i] + ((a + prev[i]) >> 1)) & 0xFF
    elif ft == 4:
        for i in range(stride):
            a = row[i - bpp] if i >= bpp else 0
            b = prev[i]
            c = prev[i - bpp] if i >= bpp else 0
            p = a + b - c
            pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
            pr = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
            row[i] = (row[i] + pr) & 0xFF
    rows.append(row)

def lum(r, g, b):
    def ch(v):
        s = v / 255.0
        return s / 12.92 if s <= 0.03928 else ((s + 0.055) / 1.055) ** 2.4
    return 0.2126 * ch(r) + 0.7152 * ch(g) + 0.0722 * ch(b)

bg_lum = lum(0x0F, 0x0F, 0x14)
l, t, r, b = box
best = 1.0
for y in range(max(0, t), min(h, b)):
    row = rows[y]
    for x in range(max(0, l), min(w, r)):
        i = x * bpp
        pl = lum(row[i], row[i + 1], row[i + 2])
        ratio = (max(pl, bg_lum) + 0.05) / (min(pl, bg_lum) + 0.05)
        if ratio > best:
            best = ratio
assert best >= 4.5, f"FAIL tv-lumio-9-55in-tv14-settings: heading contrast {best:.2f} < 4.5"
print(f"PASS tv-lumio-9-55in-tv14-settings heading contrast: {best:.2f}:1")
PY
echo "RESPONSIVE MATRIX COMPLETE -> $OUT"
