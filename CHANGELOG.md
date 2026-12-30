# Changelog

All notable changes to Kiran Beam are documented in this file.

## [1.10.0] - 2026-12-30

### Improved
- **Smoother casting on weak Wi-Fi:** the picture adjusts its quality automatically when the Wi-Fi slows down, instead of freezing or dropping frames, and climbs back smoothly when the connection clears up.

## [1.9.1] - 2026-12-28

### Changed
- **Simpler Settings:** combined Updates and Language into a single Settings view with Light, Dark, and System appearance choices, clear section spacing, larger touch targets, and easier remote navigation on TV.
- **Shared app updater:** moved Mac, Windows, Android phone, and Google TV to the suite's shared updater with download resume, retries, clearer cancel and rollback messages, and automatic resume after returning to the app on Android.

## [1.9.0] - 2026-12-27

### Added
- **Show on the TV:** share one app window, a movable and resizable part of the screen, the whole screen, or a second screen (Mac extra display; Windows via wireless display) to Google TV. Projectors continue to work in watch-only mode.
- **Phone sender:** share one app or the whole phone screen to Google TV, with a stop button in the notification.
- **One-time pairing:** pair each device once using a 6-digit code on the TV. Pairing keys are kept in the system's secure store (macOS Keychain, Windows DPAPI, or Android Keystore), later connections need no code, and the TV offers **Forget this device**.
- **Pair a second device:** after one device is paired, choose **Pair a device** on the TV to show a fresh code.

### Security
- **Mac and Windows: an update is opened only when it is proven to be ours.** The app checks the release's signature first. An update that has none, or a wrong one, is refused with a short message; nothing is opened and the installed version stays.

### Fixed
- **Finding TVs on Mac:** searches retry sooner while nothing is found and start again right away when you return to Kiran Beam from System Settings.
- **TV receiver after a cold start:** waits for Wi-Fi to be ready so the TV becomes reachable and shows its pairing code without needing a restart.
- **Windows:** pairing data is kept outside the app folder so updating keeps your paired devices.
- **Mac:** a checked update is put in place by the app itself, which closes and opens again. If the new version does not start, the previous one comes back.

### Changed
- Updated the sender and Google TV screens with clearer status badges, easier-to-read pairing codes, and remote-friendly buttons in English and Hindi.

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
