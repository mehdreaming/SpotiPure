# SpotiPure

SpotiPure is a lightweight Xposed module and companion app (`com.mehdreaming.spotipure`) for Android 12+ that keeps Spotify free of audio/video ads and sponsored banners while leaving account screens working properly.

Made by [mehdreaming](https://github.com/mehdreaming).

## Overview

| Layer | What it targets | Effect |
|---|---|---|
| **Ad transport** | `spotify.ads.esperanto.proto.*`, `spotify.ad_detection.*`, and Cosmos `NativeRouter` (`sp://ads/`, `ad-logic`) | Blocks ad requests and slot decisions before playback starts |
| **Account & stream state** | In-flight `ProductState` keys (`ads`, `audio-ads`, `video-ads`, `streaming-rules`, `shuffle-restricted`, `on-demand`) | Clears ad and shuffle flags while keeping `type` and `catalogue` intact so **Your plan** loads normally |
| **Feed & overlay UI** | `AdTagView`, `VideoControlsOverlayView`, `CMPActivity`, and sponsored `RecyclerView` cards | Collapses ad cards and zeros item offsets so no blank gaps stay behind |
| **Playback failsafe** | `PlayerState` ad tracks, `AudioTrack`, and `ContextPlayer` (`SeekTo` / `SkipNext`) | Mutes and auto-skips if an ad ever slips into the queue |
| **Companion app** | `Home`, `Filters`, `Logs`, and `About` tabs | Shows live hook status, per-filter toggles, filtered logs, and System / Light / Dark themes |

## How it works

1. **Pre-native request blocking:** Instead of waiting for an ad stream to load and muting afterward, SpotiPure hooks both Spotify's Esperanto client layer (`ClientBase`) and Cosmos `NativeRouter.resolve` to intercept ad requests early and return clean empty responses.
2. **Selective `ProductState` rewriting:** Many mods spoof the whole account tier string, which breaks account pages like **Your plan**. SpotiPure decodes `ProductState` map responses on the wire, resets only ad and playback-restriction keys, and leaves your real `type` and `catalogue` values untouched.
3. **Zero-gap UI cleanup:** Sponsored cards and consent/ad overlays (`AdTagView`, `CMPActivity`, `VideoControlsOverlayView`) are hidden during `RecyclerView` layout, with item decoration insets zeroed out so the home feed scrolls smoothly with no empty holes.
4. **Live config sync:** Toggling any switch in the **Filters** tab updates preferences and pushes changes straight into Spotify via `ContentProvider` + broadcast without needing to reconfigure LSPosed.

## Requirements

- Android 12 or newer (API 31+)
- Root with **LSPosed** or **Vector** (Xposed API 93+)
- Spotify (`com.spotify.music`, tested on `9.2.10.3040`)

## Setup

1. Download `spotipure-lsposed-signed.apk` from [Releases](https://github.com/mehdreaming/SpotiPure/releases) and install it.
2. Open **LSPosed** or **Vector Manager**, enable **SpotiPure**, and select **Spotify** in the module scope.
3. Force-stop **Spotify** from Android App Info, then open Spotify again.

## License

MIT License — see [LICENSE](LICENSE).
