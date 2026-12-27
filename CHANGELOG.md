# Changelog

All notable changes to Kiran Beam are documented in this file.

## [1.9.0] - 2026-12-27

### Added
- **Show on the TV:** share one app window, a movable/resizable part of the screen, the whole screen, or a second screen (Mac virtual display; Windows via wireless display) to Google TV, plus DLNA slow mode for projectors.
- **Phone sender:** share one app or the whole phone screen to Google TV with a foreground notification stop button.
- **Safe one-time pairing (`ks-sync` J-PAKE):** pair each device once with a 6-digit code (2 minutes, 3 tries). Secrets are stored as `tokenHash` inside macOS Keychain, Windows DPAPI, or Android Keystore — never in plain settings. Later connections ask for no code, and the TV offers **Forget this device**.
- **Mac suite-certificate signing:** sign Mac release apps with the suite certificate and JVM Hardened Runtime entitlements so Screen Recording permission survives updates.

### Security
- **Mac and Windows: an update is opened only when it is proven to be ours.** The app checks the release's signature first. An update that has none, or a wrong one, is refused with a short message; nothing is opened and the installed version stays.
- `DevOnlyCodePairing` remains strictly DEV-only (`-PksVariant=dev`) and is never used in release builds.

### Fixed
- Repaired all 7 review findings from Section 4b (Mac virtual display unmirroring before capture, Part frame moves during Starting, fail-closed invalid Part areas and retry after failed `updateConfiguration`, non-blocking `QuickReceiver` refusals, async capture stop synchronization, stale encoder callback guard, and TV Cast/Live decoder handoff).
- Hardened Windows capture (`KsLive.cpp`: finite/valid area checks, `stopping` check in `send()`, `weak_ptr` WinRT callbacks, tracked `hiddenWindows` so `KsOutline` stays excluded) and phone capture (`PhoneLive.kt`).
- **Mac Local Network auto-retry:** searches retry faster while nothing is found and restart immediately when returning to Kiran Beam from System Settings.
- **TV cold-start recovery:** `ReceiverService` retries starting when Wi-Fi becomes ready so the pairing code is always shown after a cold start.
- **Mac:** a checked update is put in place by the app itself, which closes and opens again. If the new version does not start, the previous one comes back.
- Updated `ks-core` to `v0.37.0`.

### Changed
- Polished the sender and Google TV UI with Material 3 status pills, grouped couch-readable pairing code card, clearer choice cards, and D-pad-focusable pairing/forget buttons that fit `960 × 540 dp` in English and Hindi.
- Blocked `packageDmg`, `packageMsi`, `packageDistribution`, `packageUberJar`, and `packageSignedDmg` when `-PksVariant=dev`.

### Not in 1.9.0
- Sound while showing the screen on the TV (`BM-014`).
- Lower quality / adaptive bitrate on weak Wi-Fi (`BM-015`).

## [1.8.1] - 2026-12-24

First release under the public name **Kiran Beam** (formerly KS Beam).

### Changed
- Renamed all user-facing labels, menus, window titles, installers, receiver model info, and documentation from **KS Beam** to **Kiran Beam**.
- Preserved application IDs (`com.ks.beam` / `com.ks.beam.dev`), Windows `UpgradeCode`, settings storage paths, and existing data/cache folders so remembered TVs and language preferences survive upgrading from older KS Beam builds.
- Added release metadata in `release.yml` (`display-name`, `renamed-from`, and Apple Silicon macOS note).
- Migrated to `ks-core` `v0.35.0` and KS Labs branding.
- Improved cast startup speed and stop reliability.
