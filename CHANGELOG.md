# Changelog

All notable changes to Kiran Beam are documented in this file.

## [1.8.0] - 2026-12-24

First release under the public name **Kiran Beam** (formerly KS Beam).

### Changed
- Renamed all user-facing labels, menus, window titles, installers, receiver model info, and documentation from **KS Beam** to **Kiran Beam**.
- Preserved application IDs (`com.ks.beam` / `com.ks.beam.dev`), Windows `UpgradeCode`, settings storage paths, and existing data/cache folders so remembered TVs and language preferences survive upgrading from older KS Beam builds.
- Added release metadata in `release.yml` (`display-name`, `renamed-from`, Windows beta status until real-device verification completes, and Apple Silicon macOS note).
- Migrated to `ks-core` `v0.35.0` and KS Labs branding.
- Improved cast startup speed and stop reliability.
