# ArcCast

Minimal, rootless Android Auto video and stream player built with Kotlin, Media3 ExoPlayer, and the Android Car App Library.

ArcCast renders directly onto Android Auto's car display using a private `VirtualDisplay` + `Presentation` — requiring **no root**, **no `AccessibilityService`**, **no `MediaProjection`**, and **no overlay permission**, so playback continues even when your phone screen is turned off.

## Download & Install

1. Download the latest APK from [GitHub Releases](https://github.com/Sametbsk/ArcCast/releases/latest) (Android 10+).
2. Install the APK on your phone and connect to Android Auto.
3. If ArcCast does not appear in your car launcher, enable **Unknown sources** in Android Auto developer settings on your phone.

## Features

- **Universal Web Video Casting:** Share links from video apps or browsers; site headers and banners are hidden for clean fullscreen playback.
- **Silent Share:** Keep using your current app while the shared video opens on the car display in the background.
- **One-Tap Clipboard Casting:** Send copied links via the Quick Settings tile or the active playback notification.
- **Local Video & Bring-Your-Own Live TV:** Play local videos or import your own M3U/M3U8 playlist links/files with favorites, search, and auto-reconnect.
- **In-App Updates:** Optional automatic update checks against GitHub Releases.
- **Obsidian Cinema UI:** DayNight theme, Adaptive Icon, loading/error overlays, and English + Turkish localization.

## Disclaimer

- **No built-in broadcast streams are included.** ArcCast does not host, bundle, or distribute any TV channels, IPTV lists, or copyrighted media. Users are solely responsible for their own local files, links, or M3U playlists.
- Drive safely and follow local traffic laws. Use video playback only when parked or by passengers.

<details>
<summary><strong>Build from Source</strong></summary>

Requires JDK 17 and Android SDK (API 36):

```bash
./gradlew assembleDebug
./gradlew assembleRelease
```

</details>

## License

Licensed under the [MIT License](LICENSE).
