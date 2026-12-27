---
type: Reference
title: Issues
description: The ledger of KS Beam's issues, each with its ID, when it was found, its fix and the regression test that keeps it fixed.
tags: [issues, regression, testing]
---

# Issues

Rules: [Issue tracking and regression tests](https://github.com/kumasumit/KS-Suite/blob/main/specs/issue-tracking.md). Prefix `BM`, newest first.

| ID | Found | Platform | Issue | Status | Fixed in | Test |
|---|---|---|---|---|---|---|
| BM-013 | 2026-12-27 --:-- | Mac, Windows | The packaged app could not open a secure connection to GitHub: its Java runtime was built without `jdk.crypto.ec`, so the check for updates ended in a handshake error. Reproduced with a runtime of the same modules; the packaged app itself was not tried. | fixed | 1.8.2 | `SignedUpdateTest.thePackagedAppsCanReachGitHubAndAreTheAppTheUpdaterExpects`; by hand: "Check for updates" in the packaged app |
| BM-012 | 2026-12-27 --:-- | Mac, Windows | An update was opened after a comparison with the checksum GitHub lists only; the release's signature (`SHA256SUMS.sig`) was never read, so a swapped release file would have been opened. Now an update without a valid signature, or whose file is not the one signed, is refused and nothing is opened. | fixed | 1.8.2 | `SignedUpdateTest` |
| BM-011 | 2026-12-24 06:50 | Phone | Replacing a file while the phone was locked gave up the foreground service, and Android refused it again: the TV played on, but without the wake lock, and the app said that the TV did not respond. The lock is now taken when the cast is asked for and kept until it is stopped; a refused lock no longer stops the app from following the TV. | fixed | next version | `CastLockTest.aFileThatReplacesAnotherKeepsTheLock`, `aRefusedLockDoesNotBreakTheCast` |
| BM-010 | 2026-12-24 06:50 | Senders, with a Lumio Google TV | The TV's own DLNA service reports `STOPPED` while it plays a song, so the phone or computer could have gone to sleep 30 seconds into it. A position that moves now counts as playing. | fixed | next version | `CastLockTest.aTvThatPlaysButReportsStoppedKeepsTheDeviceAwake` |
| BM-009 | 2026-12-24 06:50 | Mac, Windows | After a video ended, was paused, or the TV was switched off, the computer was kept awake until "Stop casting". | fixed | next version | `AwakeWhileTest.theComputerMayRestWithTheTvAndWakesWithIt` |
| BM-008 | 2026-12-23 --:-- | Phone | After a video ended, was paused, or the TV was switched off, the phone kept its wake lock and Wi-Fi locks for up to 6 hours, until "Stop casting". | fixed | next version | `CastLockTest.theDeviceMayRestAfterTheEndOfTheFile`, `theDeviceMayRestAfterALongPauseAndWakesWhenTheTvPlaysAgain`, `theDeviceMayRestWhenTheTvIsSwitchedOff` |
| BM-007 | 2026-12-23 --:-- | Phone | With the phone in the light theme, the clock and battery icons were black on the app's dark background. | manual | next version | Seen on a Pixel, Android 17, in the light theme: the icons are light |
| BM-006 | 2026-12-23 --:-- | Phone | A shared or chosen file that could not be opened was dropped without a message. | fixed | next version | `CastLockTest.aFileThatCannotBeOpenedIsReported` |
| BM-005 | 2026-12-23 --:-- | All | `main` did not compile with ks-core v0.35.0, which no longer has `AppUpdate.STARTUP_DELAY_MS` and `RECHECK_EVERY_MS`. Nothing reported it, because GitHub Actions is off for this repository. | fixed | next version | `GitHubUpdaterTest` (it compiles against the pinned ks-core) |
| BM-004 | 2026-12-23 --:-- | Senders | Two files cast in quick succession both started, and either could end up playing. Found in the code. | fixed | next version | `FastStartTest.aSecondFileGivenWhileTheFirstStartsIsTheOneThatPlays` |
| BM-003 | 2026-12-23 --:-- | Senders | A file cast right after "Stop casting" could be stopped by the late `Stop`. Found in the code. | fixed | next version | `FastStartTest.aFileCastRightAfterStopIsNotStoppedByIt` |
| BM-002 | 2026-12-23 --:-- | Senders, with a Whale OS projector | After "Stop casting" or quitting, the projector sometimes went on playing or showed a still picture: it reports `STOPPED` and slips back about 0.3 s later. | fixed | next version | `FastStartTest.aTvThatOnlyPausesIsStoppedAgain` |
| BM-001 | 2026-12-23 --:-- | Senders | Quitting while a cast was starting sent no `Stop`, so the TV went on playing. | fixed | next version | `FastStartTest.quittingWhileACastStartsStopsTheTv` |
