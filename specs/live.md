---
type: Specification
title: Live screen
description: How Kiran Beam sends a computer's or phone's screen to a TV or projector, by a quick way to our own TV app and a slow way to any DLNA player.
tags: [live, screen, google-tv, dlna, h264]
---

# Live screen

Code: `shared/src/jvmSharedMain/kotlin/com/ks/beam/core/live/`; the TV's side `tv/google-tv/.../LiveView.kt`. Only the JDK, Android, and `ks-sync` (`com.ks:utility-sync`, J-PAKE pairing) are used.

A capture (`ScreenSource`, `LiveScreen.kt`) gives H.264 frames without B-frames, and a keyframe when asked. `LiveCast` puts one capture and one way together; nothing is captured before the TV has accepted.

## 1. Which way (`LiveWay.of`)

| Way | When | Delay |
|---|---|---|
| Quick | The device description has `<ks:X_KSLIVE xmlns:ks="urn:kslabs-apps:beam-live" version="1">PORT</ks:X_KSLIVE>` with a version we know, and this build can pair | short, to work with |
| Slow | Every other renderer | seconds, decided by its player: for watching |
| Not possible | `GetProtocolInfo` names formats, and none is video | |

A device that names few video formats is still tried: the owner's projector plays far more than it names.

## 2. The quick way (`QuickSender`, `QuickReceiver`)

One TCP connection from the sender to the TV, `TCP_NODELAY`, small system buffers.

1. Both send `KSLV`, version 1 and 32 random bytes.
2. Each direction gets its own AES-128 key, made from the pairing and both random values, so for this connection only.
3. Every message is `length (4) | AES-128-GCM (type (1) | content) | tag (16)`. The length is authenticated. The nonce is the message's number and is not sent: a changed, repeated, missing or moved message does not open, and the session ends.
4. The sender starts (session number, name); the TV answers ready, busy or stop, or hangs up when the keys do not fit.

Then format (size, SPS, PPS) and frames go to the TV; seen, keyframe wanted and stop come back; each side says "alive" every second.

- **Pairing:** `ks-sync` J-PAKE (`KsSyncNative`) runs once per device pair with `PairingGuard` (2 minutes, 3 tries on the TV; 10 joins/hour on the sender). Both sides keep only the 32-byte `tokenHash(token)` inside OS-backed storage (macOS Keychain, Windows DPAPI, Android Keystore), never in plain settings. Each connection derives fresh `toTv`/`toSender` AES-128-GCM keys from that secret and both 32-byte nonces. Later connections ask for no code; the TV offers **Forget this device**. `DevOnlyCodePairing` stays strictly DEV-only (`-PksVariant=dev`) and is never used in release builds.
- **Limits, checked before memory is taken:** 4 MB a message to the TV, 1 KB before it has accepted and for all answers; 3 seconds for the greeting; 4 connections; one sender at a time.
- **A slow connection** never collects old frames. When the TV has not said within 120 ms that a frame arrived, frames wait (at most 6, at most 120 ms), then all are dropped and a keyframe is asked for once the way is free.
- **Lost:** 3 seconds of silence or a broken connection. The sender tries again for 10 seconds with new keys; the TV keeps the last picture meanwhile. Then both end.

## 3. The slow way (`LiveTs`, `TsMuxer`)

The same frames as an MPEG transport stream (PAT, PMT, PCR, PTS; no sound yet), served by `MediaServer` at a token address and started with the usual `SetAVTransportURI` and `Play` ([Casting](casting.md)).

- Answered with `200`, without length or ranges. DLNA: `DLNA.ORG_OP=00`, flags `8D10…` (the sender sets the pace, start and end move on, streaming, DLNA 1.5); DIDL class `videoBroadcast`, no size.
- A player starts at a keyframe. While the screen is still, the last keyframe is repeated every half second and the clock goes on, because players count seconds of video before they start.
- Each player has its own small buffer (2 seconds, 120 frames, 8 MB); one that falls behind skips to a keyframe. At most 4 connections. No player for 15 seconds ends the cast.

## 4. On the TV

- MediaCodec (asynchronous) draws on a `SurfaceView`; every picture is shown as soon as it is decoded, at most 3 frames wait for the decoder. `KEY_LOW_LATENCY` only where the decoder has it. `setPreferMinimalPostProcessing` asks for game mode.
- Back, the remote's Stop or leaving the app ends it at both ends. A live screen and a cast never play together: the newer one ends the other.
- DEV logs hold numbers only: `live shown <ms>` for each frame (received to shown) and a line with the median every 300 frames.

## 5. Choosing what to show (Mac)

`LiveState` (state), `LivePanel` (interface), `LiveScreens` (what a platform adds; null hides the entry), `MacLiveScreens` and `KsOutline.m` on the Mac.

- "Show on the TV" opens for the chosen TV: one app, part of the screen, whole screen, second screen. The last only with `canAddScreen()` and the quick way; otherwise its card says why not.
- Nothing of the native library loads before the entry is opened. Screen Recording is asked only after Start and a sentence that says why; after "Don't Allow" the entry shows where to allow it, and files can still be cast.
- **The orange outline** is made of four thin windows, so nothing lies over the inside. Around a window and a whole screen it lets clicks through; around a part it is dashed, is dragged by its edge and resized by its handles (keyboard: the arrow keys in the entry's frame box). It shows before Start only for a part. It belongs to Kiran Beam, and the capture leaves the whole app out, so it is never in the picture.
- **Stopping:** the orange button that stays on screen, an item in the system's menu bar, ⌘. and Esc in Kiran Beam, and the entry itself. The computer and its display stay awake while something is shown.
- A cast and a showing never both run: each waits until the other has told its TV to stop.
- Every `LiveResult` has its own sentence (`liveSentence`).
- The code field appears only for an unpaired TV on the quick way; paired devices reconnect with no code.

### On a phone

`PhoneLive.kt` (`mobile/android`). One choice, "Your phone's screen": Android asks at every start what is shared, one app or the entire screen (`LiveScreens.choices` and `prepare`), before the TV is asked.

- `PhoneCapture`: a `MediaProjection` draws into the phone's H.264 encoder; at most 1920 x 1080 in the screen's shape. When the phone turns, a new encoder and format follow. The virtual display gets its new surface **before** `resize`, or Android keeps the old size and the picture is tiny.
- `LiveService` (foreground, `mediaProjection`) has the notification with the stop button. The projection and the service end with the showing, also after a wrong code or when the TV does not answer.
- With one app shared, the TV is black while another app is in front. The display stays on (dimmed): Android 15 ends the sharing when the phone locks.

### On Windows

`WindowsLiveScreens.kt` and `desktop/windows/src/main/native` (`kslive.dll`, the same C functions as the Mac's library, so `NativeScreenSource` and `NativeLiveScreens` in `shared/src/desktopMain` serve both). Built by the Gradle task `liveLibrary` through `build.cmd` with Visual Studio's C++ build tools, on Windows only.

- Windows.Graphics.Capture reads the window or display; the graphics chip cuts, scales and turns it into NV12; Media Foundation encodes it (the chip's encoder, else Windows' own in software). No permission is asked. Places are in real pixels.
- `KsOutline.cpp` draws the orange outline, the movable frame and the stop button. These and Kiran Beam's own windows are left out of every capture (`WDA_EXCLUDEFROMCAPTURE`), so they are missing in screenshots too.
- Windows does not always say that a captured window was closed: the library looks itself, every 0.4 s.
- **Second screen:** Windows' own wireless display (Win+K, Miracast) to the TV's built-in receiver (`LiveScreens.connectSecondScreen`, `SecondScreen.BySystem`). An own screen would need a signed display driver. Tried on the Lumio TV: its Screen share app > Windows > Start casting, then Extend.

### Tried on a real Google TV, 2026-12-27

| From | What | Pictures/s | Arrived to shown |
|---|---|---|---|
| Mac | one app, part, whole | 33 to 46 | 27 to 30 ms |
| Mac | second screen, 1920 x 1080 | with what changes | 29 ms |
| Windows 11 laptop | one app | 50 | 28 ms |
| Windows 11 laptop | part, whole (1920 x 1080) | shown, not measured | |
| Windows 11 laptop | second screen by Windows | shown, not measured | |
| Pixel 11, Android 17 | entire screen, moving | 52 | 38 ms |
| Pixel 11, Android 17 | one app, turned, stopped on the phone and on the TV | shown, not measured | |

A phone has no second screen: Android lets no app add one for other apps.

## 6. DEV apps

`-PksVariant=dev` gives "Kiran Beam DEV", `com.ks.beam.dev`, with its own settings, beside the released apps; a DEV TV adds "(DEV)" to its name. The DEV Mac app has no updater. Release tasks refuse the switch.

```bash
./gradlew :desktop:mac:createDistributable :tv:google-tv:assembleDebug -PksVariant=dev
```

The DEV Mac app is signed ad hoc: after each new build macOS asks for Screen Recording again.

## Tests

`LiveStateTest` (every choice and end, made-up screen, TVs on loopback), `LivePanelTest` (names, keyboard; `KS_BEAM_SHOTS=<folder>` writes pictures) and `OutlineTest` (places, and the real windows kept off the screen).

`QuickTest`, `LiveTsTest` (every packet) and, by hand, `EmulatorLiveTest`, with a made-up H.264 picture (`TestPattern`). Google TV emulator, Android 14 on a Mac, 1280 x 720, 2026-12-27, received to shown:

| Frames a second | Median | 95 % | Dropped |
|---|---|---|---|
| 15 | 12 ms | 20 ms | 0 |
| 30 (three runs) | 16 to 22 ms | 43 to 70 ms | 0 or 1 |
| 60 | 111 ms | 189 ms | 190 of 720: the emulator's decoder cannot keep up |

The slow way to the TV app's own player reported `PLAYING` after 1.1 seconds. **A real TV will differ,** and none of these numbers holds capture, encoding, Wi-Fi or the panel. Not tested yet: a real TV (32-bit), the projector.

To try it on a TV: install a `-PksVariant=dev` debug APK, read the live port in logcat ("receiver ready at …, live port N"), press "Pair a device" on the TV for the 6-digit code, then `KS_BEAM_LIVE=<TV address>:N KS_BEAM_LIVE_CODE=<code> KS_BEAM_RENDERER=<description address> KS_BEAM_HOLD_MS=20000 ./gradlew :shared:desktopTest --rerun --tests '*EmulatorLiveTest*'` (or `KS_BEAM_PAIR_PORT=<pair port>` instead of `KS_BEAM_RENDERER`). The slow way: `KS_BEAM_LIVE=slow KS_BEAM_RENDERER=<description address>`.
