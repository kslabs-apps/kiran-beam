# ks-beam (Kiran Beam)

Casts videos, music, and photos from Android, Windows, or macOS to TVs and projectors over DLNA / UPnP. Package: `com.ks.beam`.

## Stack & Layout
- Kotlin Multiplatform + Compose Multiplatform, JDK 17, Gradle Kotlin DSL (`gradle/libs.versions.toml`).
- Casting: dependency-free DLNA / UPnP AV (`specs/casting.md`). No Google Cast SDK, no AirPlay.
- **5 platform folders** (never rename/merge/remove): `mobile/android` (sender APK), `tv/google-tv` (receiver APK), `desktop/mac`, `desktop/windows`, `mobile/ios` (not a target).
- `shared/src/jvmSharedMain`: core (`core/`: SSDP, AVTransport, file server, `core/receiver`), UI (`ui/`), updater (`update/`).
- `shared/src/commonMain/lang`: `en.json`, `hi.json`. `shared/src/desktopMain`: window/dialogs/settings. `shared/src/androidMain`: shared Android manifest/content-URI/settings. `shared/src/desktopTest`: fake renderer/SSDP tests.
- `desktop/{mac,windows}/src/main/native`: "Show on the TV" (`libkslive.dylib` via ScreenCaptureKit/VideoToolbox; `kslive.dll` via Windows.Graphics.Capture/Media Foundation).

## Invariants (do not break)
- **Local network only** except daily GitHub update check (`specs/constraints.md`); file server serves only the active cast file at a random-token URL.
- **Cast lock:** running cast holds `BeamPlatform.castLock` so the sender does not sleep or freeze.
- **Core purity:** `java.net`, `HttpURLConnection`, platform XML parser (DOCTYPEs refused).
- **Separate phone & TV apps:** same pkg/version/keystore; TV `versionCode` +1B, `leanback` required, `touchscreen`/`wifi` optional, banner, `com.ks.beam.FORM_FACTOR=tv`.
- **Icons:** KS Beam's own everywhere (adaptive launcher, round/mono, TV banner, `.icns`, `.ico`, window PNG).
- **Keys:** `Space` play/pause, Left/Right seek 10 s, `Esc` stop; macOS menu bar (`⌘O`, `⌘.`), Windows (`Ctrl+O`).
- **Updater:** `ks-utility` on every platform (`UpdatePlatform.ANDROID`/`GOOGLE_TV`/`current()`, `DesktopInstaller.install` checks signature). Desktop version via `-Dks.beam.version`.
- **`ks-core` (`ks-utility`):** pinned submodule at `ks-utility/` (`includeBuild("ks-utility/kotlin")`); never edit inside this repo.
- **Specs:** OKF v0.2 in `specs/` only (`specs/index.md`, `specs/log.md` `# YYYY-MM-DD`).

## Commands (wrap with `../scripts/quiet-build.sh`)
```bash
./gradlew :shared:desktopTest
./gradlew check
./gradlew :mobile:android:installDebug
./gradlew :tv:google-tv:installDebug
./gradlew :desktop:mac:run # or :desktop:windows:run
./gradlew :desktop:mac:packageReleaseDmg
```
Emulator receiver test: `adb forward tcp:49152 tcp:<port>` then `KS_BEAM_RENDERER=http://127.0.0.1:49152/desc.xml KS_BEAM_MEDIA=<file.mp4> KS_BEAM_MEDIA_HOST=10.0.2.2 ./gradlew :shared:desktopTest --tests '*EmulatorCastTest*'`.
Shrinking: R8 (`android-rules.pro`), ProGuard (`desktop-rules.pro`); `-Pks.beam.r8debug=true` tests shrunk debug. `KS_BEAM_SMOKE_TEST=<file>` runs packaged smoke check.
Releases: `vX.Y.Z` (all) or `<platform>-vX.Y.Z`. Use `graphify query` when `graphify-out/graph.json` exists; never read `build/`, `.gradle/`, `graphify-out/graph.json`.
