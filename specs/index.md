---
okf_version: "0.2"
---

# Product specifications

* [Overview](overview.md) - What KS Beam is for, the platforms it runs on, how it reaches TVs and projectors, and its tech stack.
* [Casting](casting.md) - How KS Beam finds DLNA media renderers, serves a file to them and controls playback, with the exact messages it sends.
* [Receiver](receiver.md) - The KS Beam receiver on Google TV, a DLNA media renderer that KS Beam and other DLNA apps can cast to, with the messages it answers and how it plays.
* [Live screen](live.md) - How Kiran Beam sends a computer's or phone's screen to a TV or projector, by a quick way to our own TV app and a slow way to any DLNA player.

# Plans

* [Plan to v1](plan-v1.md) - The milestones from the first DLNA sender and Google TV receiver to background receiving and screen mirroring, and what each milestone must pass.
* [Per-platform optimization plan](plan-per-platform.md) - Approved plan for making each KS Beam build (macOS, Windows, Android phone, Google TV) its own app tuned to its OS for look, input, networking, OS integrations, performance, packaging and accessibility.

# Policies

* [Releases](releases.md) - How KS Beam is released: build, test, release without waiting, one version per platform or one for all, and the owner's hand checks afterwards.
* [Constraints](constraints.md) - The privacy and network rules every change to KS Beam must keep.
* [Dependencies](dependencies.md) - Third-party dependencies are kept to the minimum; the order of preference and what must be reported for each new one.
