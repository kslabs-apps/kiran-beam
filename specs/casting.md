---
type: Specification
title: Casting
description: How KS Beam finds DLNA media renderers, serves a file to them and controls playback, with the exact messages it sends.
tags: [casting, dlna, upnp, network]
---

# Casting

Code: `shared/src/jvmSharedMain/kotlin/com/ks/beam/core/`. Standards: UPnP Device Architecture 1.1, UPnP AV `AVTransport:1`, DLNA guidelines for the `contentFeatures` and `protocolInfo` values.

## 1. Find renderers (`SsdpDiscovery`)

- Send an SSDP `M-SEARCH` to `239.255.255.250:1900` with `ST: urn:schemas-upnp-org:service:AVTransport:1` and `MX: 1`, from every IPv4 network interface that is up, not loopback and supports multicast, twice (UDP may drop one).
- Collect the unicast replies for 3 seconds. Each reply's `LOCATION` header names the device description; replies with the same `USN` device part are one device.
- Fetch each description (`DeviceDescription.parse`): `friendlyName`, `manufacturer`, `modelName`, `UDN`, and the `controlURL` of the `AVTransport` service, resolved against `URLBase` or the description's address. Up to 8 are read side by side, and each device is listed as soon as its own is read, so a slow device does not hold up the others; the search waits at most 3 seconds after its end for the last ones. Devices without an `AVTransport` service are skipped. The parser refuses DOCTYPE declarations and does not expand entities.
- **The last TV:** when a cast starts, its TV's `UDN` and description address are saved in the app's settings. The next search also asks that address directly (1.5 seconds to connect, 1.5 to answer) and chooses the TV as soon as it answers with the same `UDN`, unless the user has chosen one already. A file that waits for a TV is then cast to it, as when only one TV is found. If the address has changed, the search finds the TV as before. Not used with a test renderer (`extraRenderers`).
- **The only TV:** when 1.5 seconds have passed and exactly one device has answered, it is chosen without waiting for the search to end, unless one is chosen already. A second device that has answered but whose description is still unread prevents this. The search goes on, so a later TV is still listed.
- **Nothing found:** the search is repeated 5 seconds after it ended, at most 20 times (about 3 minutes), until a renderer answers; "Search again" starts the count anew. The message stays on screen meanwhile. On macOS it also names System Settings > Privacy & Security > Local Network, and on Windows the firewall, because either can block the app without telling it.
- Android needs a Wi-Fi multicast lock while searching (`CHANGE_WIFI_MULTICAST_STATE`), released when the search ends.

## 2. Serve the file (`MediaServer`)

- A small HTTP/1.1 server on a random port, bound to the address of the interface that reaches the renderer (found by connecting a UDP socket to the renderer's address; nothing is sent).
- Each file gets an address `/m/<token>/<name>`, where `<token>` is 128 random bits. Only registered tokens are answered; anything else gets `404`. Only `GET` and `HEAD` are accepted.
- `Range: bytes=a-b`, `a-` and `-n` are supported (`206`, `Content-Range`); an unsatisfiable range gets `416`. Every response has `Accept-Ranges: bytes`, `Content-Length`, the file's MIME type, `transferMode.dlna.org: Streaming` and `contentFeatures.dlna.org` with `DLNA.ORG_OP=01` (byte seeking).
- **A renderer that never asks for the file:** when it took the cast but has not requested the file for 5 seconds, the Windows app says that Windows may be asking whether to allow KS Beam. The message goes away with the first request.
- The server is stopped when casting stops or the app closes; files are read in place, never copied.
- **While a cast runs the server must stay reachable**, so each sender takes a cast lock (`BeamPlatform.castLock`) from the moment the cast is asked for to its end, also while one file replaces another ([Per-platform plan](plan-per-platform.md), step 2):
  - Android phone: `CastService`, a `connectedDevice` foreground service (the process is never frozen), a partial wake lock (capped at 6 hours) and Wi-Fi locks. The locks are released 30 seconds after the file ends, and 10 minutes after a pause or the TV's last answer (`CastSession.keepAwake`); a control, or the TV playing again, takes them back. The service and its notification stay until the cast ends. Its media notification and a platform `MediaSession`, marked as remote playback, give the lock screen and quick settings play/pause, ±10 s, the seek bar and stop. Headset and keyboard media keys do not reach it: Android sends them only to an app playing audio on the phone.
  - macOS: an IOKit power assertion (`PreventUserIdleSystemSleep`); the display may sleep.
  - Windows: `SetThreadExecutionState(ES_SYSTEM_REQUIRED)` on a thread held for the cast.
  - Both computers follow the same `CastSession.keepAwake` as the phone: they may sleep 30 seconds after the file ends and 10 minutes after a pause or the TV's last answer, and are kept awake again when the TV plays or a control is used.
  - The cast ends when the interface goes (window closed, app swiped away), which releases the lock.

## 3. Play (`AvTransport`)

SOAP 1.1 POSTs to the control URL, `SOAPACTION: "<serviceType>#<Action>"`, `InstanceID` 0:

| Step | Action | Arguments |
|---|---|---|
| Load | `SetAVTransportURI` | `CurrentURI` = the file's address, `CurrentURIMetaData` = DIDL-Lite (below) |
| Start | `Play` | `Speed` = `1` |
| Pause / resume | `Pause` / `Play` | |
| Stop | `Stop` | |
| Seek | `Seek` | `Unit` = `REL_TIME`, `Target` = `H:MM:SS` |
| Progress (every second while casting) | `GetPositionInfo`, `GetTransportInfo` | reads `RelTime`, `TrackDuration`, `CurrentTransportState` |

- DIDL-Lite: one `item` with `dc:title`, `upnp:class` (`object.item.videoItem`, `object.item.audioItem.musicTrack` or `object.item.imageItem.photo`) and a `res` with `protocolInfo="http-get:*:<mime>:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"` and `size`. Some TVs refuse a file without this metadata.
- A SOAP fault is shown with its UPnP error code (for example 714, "illegal MIME type": the TV cannot play that format).
- Requests time out after 5 seconds.

### Volume (`RenderingControl`)

- When the device description has a RenderingControl service, KS Beam reads its volume (`GetVolume`, `Channel` `Master`) as a cast starts and sets it (`SetVolume`, 0 to 100) from the slider, the desktops' up and down keys and the phone's volume buttons (the cast's MediaSession has an absolute volume, so Android's volume panel shows the TV's). A renderer without one has no volume control in KS Beam.

### Reliability

- A SOAP request that fails at the connection level (often a kept-alive connection the TV already closed) is sent once more; the TV refusing an action (a UPnP error) is not retried.
- When a new file replaces a running cast on the same TV, the old cast's `Stop` is sent and finished (3 seconds at most) before the new file's `SetAVTransportURI`, so a late `Stop` never stops the new file. When the TV confirmed that `Stop`, no second one is sent. A cast that moves to another TV does not wait for the first. The same wait applies to a file cast right after "Stop casting".
- When no file follows, the TV is watched for 0.8 seconds after `Stop` (every 0.2 seconds) and told again if it still plays or is paused: Whale OS projectors can report `STOPPED` and slip back.
- A cast that is still starting can be stopped or replaced: its `Stop` is sent after its last start command, and the newest file wins.

## 4. Formats

The renderer decodes the file, so what plays depends on the TV. KS Beam sends the file as it is (no transcoding) with a MIME type from its extension: mp4, m4v, mkv, webm, mov, avi, ts for video; mp3, m4a, aac, flac, wav, ogg for audio; jpg, png, gif, webp for photos. MP4 (H.264, AAC) and MP3 play on nearly every TV.

## Tested renderers

| Renderer | Tested | Result |
|---|---|---|
| Whale OS projector (Zeasn "AV Renderer Device") | 2026-12-23, from macOS and a Pixel (Android 17) | It answered the search only while switched on and on the same Wi-Fi. MP4 (H.264, HEVC) and MKV (H.264) videos, WebM (VP9) and MP3 were accepted and reported `PLAYING`; a JPEG photo was accepted and reported `PAUSED_PLAYBACK`. Pause, play, seek and volume work. Its `GetProtocolInfo` names only MPEG and WMV, so that list must not be used to refuse files. The owner saw the picture and heard the sound of the test videos. |
| Google TV's own DLNA service (Lumio Vision, "Plutinosoft AV Renderer Device") | 2026-12-24, from macOS and Windows 11 | It answers a search within 0.1 seconds. MP4 (H.264) and MKV (HEVC) videos, an MP3 and a JPEG were shown, checked with pictures taken from the TV. Pause, play, 10 seconds forward and stop work, and after a stop the TV returns to its home screen. For a song it reports `STOPPED` while the position moves ([Issues](issues.md), BM-010), and a photo keeps the duration of the file before it. Its service stopped answering for some seconds when asked for its state about ten times a second, so do not poll faster than the app does (once a second). From Windows, the first cast waited in `TRANSITIONING` until the user allowed KS Beam in the firewall question, then played by itself; closing the app stopped the TV. |

Times on it, from launching the Mac app to `PLAYING`, 6 runs each, with the file handed over 1.2 seconds after the launch: 3.9 to 4.2 seconds for a TV that is not remembered, 1.4 to 1.5 seconds for the last TV. Replacing a file: 0.2 to 0.6 seconds, 10 runs. Quitting ended in `STOPPED` in all 18 runs with the final behaviour, half of them while the cast was starting.

From the phone (debug build): a video shared to the closed app reported `PLAYING` 0.4 to 0.9 seconds after the share was sent (9 runs), replacing a file took 0.1 to 0.5 seconds (5 runs; both timed from the return of the `adb` command, so add a few tenths of a second). A video, a song and a photo were accepted; pause, play, the 10-second steps, the position and volume sliders, the phone's volume keys, the media session's pause and play, and 45 seconds with the screen off worked. "Stop casting" ended in `STOPPED` and released the Wi-Fi locks.
