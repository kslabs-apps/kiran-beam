#!/usr/bin/env bash
. "$(dirname "$0")/lib.sh"
case "${KS_TEST_DEVICE:-mac}" in
  mac) ./gradlew --no-daemon :shared:desktopTest :desktop:mac:test ;;
  windows) on_windows "Run ./gradlew.bat --no-daemon :shared:desktopTest :desktop:windows:test" ;;
  *) echo "no such device here: $KS_TEST_DEVICE" >&2; exit 2 ;;
esac
