#!/usr/bin/env bash
# DEV only: tries the real screen capture of "Show on the TV" on this Mac. Nothing leaves the Mac.
#   desktop/mac/aiDevTest/live-try.sh own            a small test window of its own, behind the others
#   desktop/mac/aiDevTest/live-try.sh windows        lists the windows with their numbers
#   desktop/mac/aiDevTest/live-try.sh window 1234    that window, 10 seconds
#   desktop/mac/aiDevTest/live-try.sh part           a rectangle that walks over the screen, 10 seconds
#   desktop/mac/aiDevTest/live-try.sh whole          the whole screen, 10 seconds
#   desktop/mac/aiDevTest/live-try.sh second         adds a second screen for 30 seconds (Ctrl+C ends it sooner)
#   desktop/mac/aiDevTest/live-try.sh ask            opens macOS's Screen Recording question
# Pictures and numbers: desktop/mac/build/aiDevTest/. Java runs from here, not from Gradle, so that the
# permission belongs to the app this is typed in (Terminal).
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
cd "$root"
quiet="$root/../../KS-Suite/scripts/quiet-build.sh"
if [[ -x "$quiet" ]]; then "$quiet" ./gradlew :desktop:mac:liveTryClasspath; else ./gradlew -q :desktop:mac:liveTryClasspath; fi
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Dapple.awt.UIElement=true \
  -Dcompose.application.resources.dir="$root/desktop/mac/build/live/test/macos-arm64" \
  -cp "$(cat desktop/mac/build/live/try.classpath)" com.ks.beam.mac.live.LiveTryKt "$root/desktop/mac/build/aiDevTest" "$@"
