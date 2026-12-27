# Changelog

All notable changes to Kiran Beam are documented in this file.

## [1.8.2] - Unreleased

### Security
- **Mac and Windows: an update is opened only when it is proven to be ours.** The app checks the release's signature first. An update that has none, or a wrong one, is refused with a short message; nothing is opened and the installed version stays.

### Changed
- **Mac:** a checked update is put in place by the app itself, which closes and opens again. If the new version does not start, the previous one comes back.
- Updated `ks-core` to `v0.37.0`.

### Fixed
- **Mac and Windows: the check for updates could not reach GitHub**, because a part of the Java runtime was left out of the app. If your copy says that it could not check, download this version once by hand from kslabs-apps.github.io.

## [1.8.1] - 2026-12-24

First release under the public name **Kiran Beam** (formerly KS Beam).

### Changed
- Renamed all user-facing labels, menus, window titles, installers, receiver model info, and documentation from **KS Beam** to **Kiran Beam**.
- Preserved application IDs (`com.ks.beam` / `com.ks.beam.dev`), Windows `UpgradeCode`, settings storage paths, and existing data/cache folders so remembered TVs and language preferences survive upgrading from older KS Beam builds.
- Added release metadata in `release.yml` (`display-name`, `renamed-from`, and Apple Silicon macOS note).
- Migrated to `ks-core` `v0.35.0` and KS Labs branding.
- Improved cast startup speed and stop reliability.
