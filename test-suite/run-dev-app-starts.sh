#!/usr/bin/env bash
# The DEV app has its own name, id and settings, so the released app and its data stay untouched.
. "$(dirname "$0")/lib.sh"
case "${KS_TEST_DEVICE:-mac}" in
  mac)
    ./gradlew --no-daemon :desktop:mac:createDistributable -PversionName=0.0.0 -PksVariant=dev
    out="$(mktemp -d)"; trap 'rm -rf "$out"' EXIT
    KS_BEAM_SMOKE_TEST="$out/smoke.txt" "desktop/mac/build/compose/binaries/main/app/Kiran Beam DEV.app/Contents/MacOS/Kiran Beam DEV" >"$out/log" 2>&1 & app=$!
    for _ in $(seq 60); do [ -s "$out/smoke.txt" ] && break; sleep 1; done
    if [ "$(cat "$out/smoke.txt" 2>/dev/null)" != ok ]; then
      echo "start-up check: $(cat "$out/smoke.txt" 2>/dev/null || echo 'no answer within 60 s')"; tail -20 "$out/log"
      kill "$app" 2>/dev/null || true; exit 1
    fi
    wait "$app" || true
    echo "start-up check: ok" ;;
  windows)
    on_windows "Run ./gradlew.bat --no-daemon :desktop:windows:createDistributable '-PversionName=0.0.0' '-PksVariant=dev'
\$exe = Get-ChildItem -Recurse desktop/windows/build/compose/binaries/main/app -Filter 'Kiran Beam DEV.exe' | Select-Object -First 1
if (-not \$exe) { Write-Output 'the DEV app was not built'; exit 1 }
\$smoke = Join-Path (Get-Location) 'build/smoke.txt'; Remove-Item \$smoke -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force build | Out-Null
\$env:KS_BEAM_SMOKE_TEST = \$smoke
\$app = Start-Process \$exe.FullName -PassThru
for (\$i = 0; \$i -lt 60 -and -not (Test-Path \$smoke); \$i++) { Start-Sleep -Seconds 1 }
Start-Sleep -Milliseconds 300
\$r = if (Test-Path \$smoke) { (Get-Content \$smoke -Raw) } else { 'no answer within 60 s' }
if (\$r -ne 'ok') { Stop-Process -Id \$app.Id -Force -ErrorAction SilentlyContinue; Write-Output \"start-up check: \$r\"; exit 1 }
\$app.WaitForExit(10000) | Out-Null
Write-Output 'start-up check: ok'" ;;
  *) echo "no such device here: $KS_TEST_DEVICE" >&2; exit 2 ;;
esac
