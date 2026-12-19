# ArcCast

Minimal, rootless Android Auto video and stream player built with Kotlin, Media3 ExoPlayer, and the Android Car App Library.

ArcCast renders directly onto Android Auto's car display surface using a private `VirtualDisplay` + `Presentation`. It requires **no root**, **no `AccessibilityService`**, **no `MediaProjection`**, and **no `SYSTEM_ALERT_WINDOW`** permission — so playback continues even when your phone screen is turned off.

## Features

- **Universal Web Video Casting:** Share links from video apps or browsers (YouTube, Vimeo, Dailymotion, Instagram, X, and more). A smart isolation engine hides site headers, banners, and sidebars so only the clean video plays on the car display.
- **Silent Share (Stay in Your App):** Sharing sends content directly to the car display in the background without pulling you away from the app you are using (toggleable in Settings).
- **Quick Settings Tile & Notification Action:** Copy any video link and tap the *Cast from Clipboard* tile or notification action to switch videos with one tap.
- **Local Video & Bring-Your-Own Live TV (M3U/HLS):** Pick local gallery videos or import your own M3U/M3U8 playlist links or files with favorites, search, category pills, and automatic reconnection on brief network drops.
- **In-App GitHub Updates:** Optionally checks [GitHub Releases](https://github.com/Sametbsk/ArcCast/releases) for newer versions and lets you download and install updates right from Settings.
- **Obsidian Cinema Theme (DayNight):** Adapts automatically to your phone's light or dark theme, including an Android Adaptive Icon with monochrome support and smooth loading/error overlays on the car display.
- **Bilingual UI:** English (default) and Turkish (`values-tr`).

## Disclaimer & Legal

- **No built-in broadcast streams are included.** ArcCast does not host, bundle, or distribute any TV channels, IPTV lists, or copyrighted media. Users are solely responsible for adding their own legal local videos, links, or M3U playlists.
- Drive safely and obey local traffic laws. Use video playback only when parked or by passengers.

## Requirements

- Android 10+ (`minSdk = 29`), tested up to Android 16 (`targetSdk = 36`).
- Android Studio / JDK 17 / Gradle 8.13.
- Android Auto Desktop Head Unit (DHU) for desktop testing.

## Build

```bash
./gradlew assembleDebug
# Release build (with R8 minification & resource shrinking)
./gradlew assembleRelease
```

### Signed Release Builds (Optional)

To produce a signed `app-release.apk`, create an untracked `keystore.properties` file in the project root:

```properties
storeFile=/path/to/your-release.jks
storePassword=your_store_password
keyAlias=your_alias
keyPassword=your_key_password
```

Without `keystore.properties`, `./gradlew assembleRelease` still succeeds and produces an unsigned release APK for CI verification.

## Testing with Android Auto DHU

1. Enable **Developer Mode** in Android Auto settings on your phone, enable **Unknown sources**, and tap **Start head unit server**.
2. Forward port `5277` and start DHU:

```bash
adb forward tcp:5277 tcp:5277
desktop-head-unit
```

## License

Licensed under the [MIT License](LICENSE).
