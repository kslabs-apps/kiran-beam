# Kiran Beam (`ks-beam`)

Local-network DLNA/UPnP media caster (`com.ks.beam`, Class C) for Android, Google TV, macOS, and Windows built with Kotlin/Compose Multiplatform.
Read `specs/index.md` first, then open only the spec page you need.

## Where Things Are

- `shared/src/commonMain/` — UI, casting state, discovery, playlists, settings, EN/HI strings.
- `shared/src/desktopMain/` — desktop HTTP server, sleep assertion, tray/window wiring.
- `desktop/mac/`, `desktop/windows/`, `mobile/android/`, `tv/google-tv/`, `mobile/ios/` (`.gitkeep`).
- `specs/` — OKF v0.2 specs, `progress.md`, `issues.md` (`BM`), and `log.md`.

## Commands

Wrap heavy Gradle builds with `../scripts/quiet-build.sh` (16 GB RAM build lock):

- Tests & checks: `../scripts/quiet-build.sh ./gradlew :shared:desktopTest :shared:check`
- Phone / TV debug APK: `../scripts/quiet-build.sh ./gradlew -PksVariant=dev :mobile:android:assembleDebug :tv:google-tv:assembleDebug`
- Mac `.dmg`: `../scripts/quiet-build.sh ./gradlew :desktop:mac:packageDmg`
- Windows `.msi`: `../scripts/quiet-build.sh ./gradlew :desktop:windows:packageMsi`

## Rules Broken Most Often

1. **Author & zero AI attribution (D60):** Commit with the git name that is already set, with no Co-authored-by or AI attribution lines.
2. **Never touch the projector:** Device tests target the Google TV (`Lumio`) only, never the projector. Use `.dev` IDs and `KS-Suite/scripts/ks-lock.sh`.
3. **Never edit `ks-utility/` here:** Change it in `ks-core`, tag it, then bump the submodule pin. Keep all 5 platform folders.
4. **LAN safety:** Validate fetched device descriptions without following cross-host redirects (`instanceFollowRedirects = false`).
5. **Testing & round limit (D80):** Every bug found in real use or testing gets a small, fast test that shows it, then the fix. The test stays in the suite for good. If it can't be automated, add a short check to the device round. A test round, and the whole suite, takes 20 minutes at most.
