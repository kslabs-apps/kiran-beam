# Shared by the cases. The Mac runs in this checkout. The Windows PC (`ssh win-test`) runs in a clone of
# the pushed commit under C:\ks-windows-test\dev, removed by hand after the round.
set -euo pipefail
cd "$(dirname "$0")/.."
SHA="$(git rev-parse HEAD)"
WIN_DIR="C:/ks-windows-test/dev/beam-round-${SHA:0:12}"

# $1: PowerShell, run in the clone of this very commit; its first failing program ends it.
on_windows() {
  local url script
  url="$(git remote get-url origin)"
  script="\$ErrorActionPreference = 'Continue'; \$ProgressPreference = 'SilentlyContinue'
function Run { & \$args[0] @(\$args | Select-Object -Skip 1); if (\$LASTEXITCODE -ne 0) { Write-Output \"failed: \$args\"; exit 1 } }
\$env:JAVA_HOME = [Environment]::GetEnvironmentVariable('JAVA_HOME', 'Machine')
if (-not \$env:JAVA_HOME) { \$env:JAVA_HOME = (Get-ChildItem 'C:\\Program Files\\Eclipse Adoptium' -Filter 'jdk-17*' | Select-Object -First 1).FullName }
New-Item -ItemType Directory -Force 'C:/ks-windows-test/dev' | Out-Null
if (-not (Test-Path '$WIN_DIR/.ready')) {
  if (Test-Path '$WIN_DIR') { Remove-Item -Recurse -Force '$WIN_DIR' }
  Run git clone --quiet --no-checkout '$url' '$WIN_DIR'
  Run git -C '$WIN_DIR' -c advice.detachedHead=false checkout --quiet '$SHA'
  Run git -C '$WIN_DIR' submodule update --quiet --init ks-utility
  New-Item '$WIN_DIR/.ready' | Out-Null
}
if ((git -C '$WIN_DIR' rev-parse HEAD).Trim() -ne '$SHA') { Write-Output 'another commit'; exit 1 }
Set-Location '$WIN_DIR'
$1
exit 0"
  # On standard input: too long for a command line. "exit" inside -Command - keeps its code.
  printf '%s\n' "$script" | iconv -f UTF-8 -t UTF-16LE | base64 | tr -d '\n' |
    ssh win-test 'powershell -NoProfile -NonInteractive -Command "$t=[Console]::In.ReadToEnd().Trim(); $s=[Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($t)); & ([scriptblock]::Create($s))"'
}
