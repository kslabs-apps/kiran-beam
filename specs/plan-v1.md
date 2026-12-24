---
type: Plan
title: Plan to v1
description: The milestones from the first DLNA sender and Google TV receiver to background receiving and screen mirroring, and what each milestone must pass.
tags: [plan, milestones]
---

# Plan to v1

## Milestone 1: cast a file, and receive on Google TV (released as v1.0.1; v1.0.0 was never released)

- Shared casting core: discovery, the file server, playback control ([Casting](casting.md)), with unit tests that run against a fake renderer.
- Interface on Android, Windows and macOS: the renderers found, choose a file, cast, play/pause, seek ±10 s and by the bar, stop. Language setting (Same as the system, English, हिंदी).
- The receiver on Google TV, brought forward from milestone 3 so all four platforms have something to install ([Receiver](receiver.md)).
- CI (Android, Windows) and releases through ks-utility's shared release workflow.
- Done when: `./gradlew :shared:desktopTest check` passes; the Android app installs and runs on the phone emulator; the macOS app runs; a file plays on a real DLNA TV or projector (owner's hand check).

## Milestone 2: everyday use

- Photo slideshows and a queue of files, remembered last renderer (built: [Casting](casting.md), section 1), volume (`RenderingControl`), a notification with controls on Android while casting, casting from other apps through Android's share menu.
- The receiver keeps running in the background (a foreground service) and can be started from the TV's cast menu.

## Found in the device tests, not built (2026-12-23)

- **Volume slider and accessibility:** setting the slider through macOS accessibility changes nothing, while the arrow keys and a drag do. Check with VoiceOver and by hand; if it is Compose's limit, add "louder" and "quieter" actions as the position slider has for seeking.
- **Mac, Local Network blocked:** macOS can block a newly built or updated app from the network without the app being told; it then finds no TV, although the TV is there (seen on 2026-12-24: the same build found it at once when started from a terminal that has the permission). When a Mac finds nothing, say so and name System Settings > Privacy & Security > Local Network, as the Windows app explains the firewall.
- **Windows firewall question during the first cast:** the app shows the file as casting while the TV still waits for the user to click Allow. When a TV stays in `TRANSITIONING` for 5 seconds, say that Windows may be asking.
- **A live screen without a receiver app:** a trial outside the app sent a Windows desktop (720p, 4 Mbps, MPEG-TS, no sound) to a Google TV's own DLNA service, about 3 seconds behind; a Whale OS projector took the same kind of stream the day before. Good enough for slides and dashboards, not for control. It could be a first "cast a window" step before milestone 3.
- **A search that finds nothing** is not repeated by itself. Search again while the window is open and a file waits.
- **"Forward 10 seconds"** and "Back 10 seconds" break into two lines on the phone, in Hindi too, and "Forward 10 seconds" in the Mac window's normal width.
- **Name:** the window, the package and the installers still say "KS Beam", not Kiran Beam.
- **Local network question (Android 17):** it appears before the app's first screen. Show the screen first and ask with a reason.
- **DEV id:** debug builds use the production id `com.ks.beam`; the suite's device tests need `com.ks.beam.dev`. The phone test used a Gradle init script for it.
- **Updater:** still the app's own GitHub updater; the other apps use ks-core's shared one.

## Milestone 3: screen mirroring

- Screen mirroring from Android (`MediaProjection`) and the desktops to the receiver, if the owner wants it: a KS Beam protocol of its own, since DLNA has none.

## Open questions for the owner

- Whether ks-jaiplayer should also offer a "receive casts" mode, or hand KS Beam's received videos to its player. Either would be a cross-repo contract.
- ~~App updates~~: decided 2026-11-27. The owner chose to add ks-utility's updater on every platform (phone, Google TV, Mac, Windows), not the `no-updater` exception. Built in v1.7.0 ([Constraints](constraints.md)).
